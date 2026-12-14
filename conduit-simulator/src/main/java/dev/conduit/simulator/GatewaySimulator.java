package dev.conduit.simulator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/**
 * 一台模拟网关的协议逻辑（V0.4-D spec 6，不含 MQTT 连接，由 {@link GatewayFleet} 驱动）：
 * <ul>
 *   <li>每次（重）连接后对全部子设备发 {@code up/sub/login}（平台不记忆网关重连前的子设备在线状态），再为它们发影子 get；</li>
 *   <li>每批为每台子设备生成一条读数，合成 {@code up/sub/property}（带批次 id，每批最多 200 个条目、256 KiB，超出分成多批）；</li>
 *   <li>批次与直连可靠上报同一语义：放进 {@link PendingReportQueue}，收到 {@code down/sub/ack} 才删除，超时原样重发
 *       （同一 id、同一条目 ts），待确认满了暂停产生新批次；</li>
 *   <li>{@code down/sub/service} / {@code down/sub/shadow} 按报文里的 deviceKey 交给该子设备的 {@link CommandResponder} /
 *       {@link ShadowResponder}，回执加上 deviceKey 发到 {@code up/sub/reply} / {@code up/sub/shadow}；</li>
 *   <li>间歇离线期间不产生新批次、不重发。</li>
 * </ul>
 * 线程安全：批次生成串行（synchronized），队列与响应器各自同步。真实网关应把待确认批次持久化。
 */
public final class GatewaySimulator {

    private static final Logger log = LoggerFactory.getLogger(GatewaySimulator.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 一条网关报文最多的条目数（spec 6.1）。 */
    static final int MAX_ENTRIES = 200;
    /** 一条网关报文的字节上限（spec 6.1）。 */
    static final int MAX_BATCH_BYTES = 256 * 1024;
    /** 批次外层（{"id":...,"devices":[]}）的预留字节，含 id 本身。 */
    private static final int ENVELOPE_RESERVE = 256;
    /** 第一批没有「上一批」时按 60 秒积分累计量。 */
    private static final double DEFAULT_INTERVAL_SECONDS = 60;

    /** 发出一条 QoS 1 报文。 */
    @FunctionalInterface
    interface Link {
        void publish(String topic, byte[] payload);
    }

    /** 延迟执行（模拟设备执行耗时）；调度器已关闭时实现应静默丢弃。 */
    @FunctionalInterface
    interface Delayer {
        void schedule(Runnable task, long delayMillis);
    }

    /** 一台子设备的模拟状态：读数来源与它自己的指令 / 影子响应器（按 id / 版本去重各自独立）。 */
    private record ChildState(SimulatedGateway.Child child, CommandResponder commands, ShadowResponder shadow) {
    }

    private final SimulatedGateway gateway;
    private final Link link;
    private final Delayer delayer;
    private final Duration ackTimeout;
    private final PendingReportQueue pending;
    private final Map<String, ChildState> children = new LinkedHashMap<>();
    private final String topicPrefix;
    /** 批次 id 的前缀：网关 Key + 本次启动时刻，避免重启后与上一轮迟到的回执撞 id。 */
    private final String idPrefix;
    private volatile boolean offline;
    private long seq;
    private long lastTs;
    private long lastBatchAt;

    /**
     * @param gateway    要模拟的网关与子设备
     * @param link       发布报文（QoS 1）
     * @param delayer    回执前的延迟执行
     * @param ackTimeout 等待 down/sub/ack 的超时，超时后原样重发
     * @param maxPending 最多保留的待确认批次数，达到后暂停产生新批次
     */
    GatewaySimulator(SimulatedGateway gateway, Link link, Delayer delayer, Duration ackTimeout, int maxPending) {
        if (ackTimeout.isZero() || ackTimeout.isNegative()) {
            throw new IllegalArgumentException("ackTimeout must be positive");
        }
        this.gateway = gateway;
        this.link = link;
        this.delayer = delayer;
        this.ackTimeout = ackTimeout;
        this.pending = new PendingReportQueue(maxPending);
        DeviceCredentials d = gateway.credentials();
        this.topicPrefix = "conduit/%s/%s/".formatted(d.productKey(), d.deviceKey());
        this.idPrefix = d.deviceKey() + "-" + Long.toString(System.currentTimeMillis(), 36) + "-";
        for (SimulatedGateway.Child child : gateway.children()) {
            children.put(child.deviceKey(), new ChildState(child,
                    new CommandResponder(Clock.systemUTC(), new Random()), new ShadowResponder(new Random())));
        }
    }

    /** 网关自己的 Key。 */
    String deviceKey() {
        return gateway.credentials().deviceKey();
    }

    /** 网关下行订阅过滤器 {@code conduit/{pk}/{dk}/down/#}（spec 6.2）。 */
    String downlinkFilter() {
        return topicPrefix + "down/#";
    }

    /** 设置间歇离线状态：离线期间不产生新批次、不重发。 */
    void setOffline(boolean offline) {
        this.offline = offline;
    }

    /** 待确认批次数。 */
    int pending() {
        return pending.size();
    }

    /**
     * 网关连上（含每次重连）且下行订阅已生效后调用：对全部子设备发 login（按 200 个一条），再发影子 get，
     * 请平台补发经网关在线子设备的期望文档。没有子设备时什么也不发。
     */
    void onConnected() {
        List<String> keys = new ArrayList<>(children.keySet());
        for (int from = 0; from < keys.size(); from += MAX_ENTRIES) {
            ObjectNode body = JSON.createObjectNode();
            ArrayNode devices = body.putArray("devices");
            keys.subList(from, Math.min(keys.size(), from + MAX_ENTRIES)).forEach(devices::add);
            link.publish(topicPrefix + "up/sub/login", bytes(body));
        }
        for (int from = 0; from < keys.size(); from += MAX_ENTRIES) {
            ObjectNode body = JSON.createObjectNode();
            ArrayNode devices = body.putArray("devices");
            keys.subList(from, Math.min(keys.size(), from + MAX_ENTRIES))
                    .forEach(key -> devices.addObject().put("deviceKey", key).put("method", "get"));
            link.publish(topicPrefix + "up/sub/shadow", bytes(body));
        }
        if (!keys.isEmpty()) {
            log.debug("Gateway {} logged in {} sub-devices", deviceKey(), keys.size());
        }
    }

    /**
     * 生成并发布一批属性：每台子设备一条读数（同一个 ts，严格大于上一批），按条目数与字节上限分成一条或多条报文，
     * 每条带自己的批次 id、先放进待确认队列再发布。
     *
     * @param now 当前时间（毫秒），也是条目 ts 的下限
     * @return 发出的批次 id；离线、没有子设备或待确认已满时为空
     */
    synchronized List<String> publishBatch(long now) {
        if (offline || children.isEmpty() || !pending.hasCapacity()) {
            return List.of();
        }
        long ts = Math.max(now, lastTs + 1);
        double intervalSeconds = lastBatchAt == 0 ? DEFAULT_INTERVAL_SECONDS
                : Math.max(0.001, (now - lastBatchAt) / 1000.0);
        List<byte[]> entries = new ArrayList<>(children.size());
        for (ChildState state : children.values()) {
            try {
                entries.add(bytes(entry(state.child(), ts, state.child().readings().next(ts, intervalSeconds))));
            } catch (RuntimeException e) {
                log.warn("Gateway {} cannot generate a reading for sub-device {}, skipped in this batch",
                        deviceKey(), state.child().deviceKey(), e);
            }
        }
        lastTs = ts;
        lastBatchAt = now;
        List<String> ids = new ArrayList<>();
        for (List<byte[]> chunk : chunks(entries)) {
            String id = idPrefix + (++seq);
            byte[] payload = batch(id, chunk);
            String topic = topicPrefix + "up/sub/property";
            if (!pending.offer(id, topic, payload, now)) {
                log.debug("Gateway {} pending queue is full, remaining entries of this batch dropped", deviceKey());
                break;
            }
            log.debug("Gateway {} publishing batch {} entries={} bytes={}", deviceKey(), id, chunk.size(),
                    payload.length);
            link.publish(topic, payload);
            ids.add(id);
        }
        return ids;
    }

    /**
     * 原样重发超过 ackTimeout 仍未确认的批次（同一 id 与条目 ts，平台按子设备 + ts 幂等覆盖）。
     *
     * @return 重发的批次数；离线时为 0
     */
    int resendExpired(long now) {
        if (offline) {
            return 0;
        }
        List<PendingReportQueue.PendingReport> expired = pending.claimExpired(now, ackTimeout);
        for (PendingReportQueue.PendingReport report : expired) {
            log.debug("Gateway batch ack timed out, resending: gateway={} id={}", deviceKey(), report.id());
            link.publish(report.topic(), report.payload());
        }
        return expired.size();
    }

    /**
     * 处理一条下行报文（订阅的是 {@code down/#}，网关自己的直连下行一律忽略）。
     *
     * @param topic   完整 topic
     * @param payload 报文；不记录内容
     */
    void onMessage(String topic, byte[] payload) {
        if (!topic.startsWith(topicPrefix)) {
            return;
        }
        switch (topic.substring(topicPrefix.length())) {
            case "down/sub/ack" -> ApplicationAck.id(payload).ifPresentOrElse(id -> {
                if (pending.acknowledge(id)) {
                    log.debug("Gateway batch acked: gateway={} id={} pending={}", deviceKey(), id, pending.size());
                } else {
                    log.debug("Ignoring unknown or duplicate batch ack: gateway={} id={}", deviceKey(), id);
                }
            }, () -> log.debug("Ignoring malformed batch ack for gateway {}", deviceKey()));
            case "down/sub/service" -> onService(payload);
            case "down/sub/shadow" -> onShadow(payload);
            default -> log.debug("Gateway {} ignoring downlink {}", deviceKey(), topic);
        }
    }

    /** 子设备指令：延迟 200～800 ms 后交给该子设备的响应器（按 id 去重），回执加 deviceKey 发到 up/sub/reply。 */
    private void onService(byte[] payload) {
        Optional<ChildState> state = target(payload);
        if (state.isEmpty()) {
            return;
        }
        ChildState s = state.get();
        delayer.schedule(() -> {
            try {
                s.commands().handle(s.child().productName(), payload, s.child().overrides())
                        .ifPresent(reply -> publishEntry("up/sub/reply", s.child().deviceKey(), reply));
            } catch (RuntimeException e) {
                log.warn("Gateway {} command handling failed for sub-device {}", deviceKey(), s.child().deviceKey(), e);
            }
        }, s.commands().replyDelayMillis());
    }

    /** 子设备影子文档：立即按版本规则应用（保持到达顺序），响应延迟 200～800 ms 后加 deviceKey 发到 up/sub/shadow。 */
    private void onShadow(byte[] payload) {
        Optional<ChildState> state = target(payload);
        if (state.isEmpty()) {
            return;
        }
        ChildState s = state.get();
        try {
            s.shadow().handle(payload, s.child().overrides()).ifPresent(response -> delayer.schedule(
                    () -> publishEntry("up/sub/shadow", s.child().deviceKey(), response),
                    s.shadow().replyDelayMillis()));
        } catch (RuntimeException e) {
            log.warn("Gateway {} shadow handling failed for sub-device {}", deviceKey(), s.child().deviceKey(), e);
        }
    }

    /** 下行报文里的目标子设备；报文非法或子设备不在本网关名下时为空（只记 DEBUG）。 */
    private Optional<ChildState> target(byte[] payload) {
        JsonNode root;
        try {
            root = JSON.readTree(payload);
        } catch (IOException | RuntimeException e) {
            log.debug("Gateway {} ignoring unparseable downlink", deviceKey());
            return Optional.empty();
        }
        JsonNode key = root == null ? null : root.get("deviceKey");
        ChildState state = key != null && key.isTextual() ? children.get(key.textValue()) : null;
        if (state == null) {
            log.debug("Gateway {} ignoring downlink without a known sub-device", deviceKey());
        }
        return Optional.ofNullable(state);
    }

    /** 把子设备的直连回执包成一个条目的网关批次 {@code {"devices":[{"deviceKey":...,原回执字段}]}} 并发布。 */
    private void publishEntry(String suffix, String deviceKey, byte[] response) {
        try {
            ObjectNode entry = JSON.createObjectNode().put("deviceKey", deviceKey);
            entry.setAll((ObjectNode) JSON.readTree(response));
            ObjectNode body = JSON.createObjectNode();
            body.putArray("devices").add(entry);
            link.publish(topicPrefix + suffix, bytes(body));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 一个属性条目：standard-json 为 {deviceKey, ts, params}，flat-json 为 {deviceKey, ts, 测点...}。 */
    private static ObjectNode entry(SimulatedGateway.Child child, long ts, Map<String, Object> reading) {
        ObjectNode entry = JSON.createObjectNode().put("deviceKey", child.deviceKey()).put("ts", ts);
        ObjectNode points = child.format() == PayloadFormat.FLAT ? entry : entry.putObject("params");
        reading.forEach((k, v) -> points.set(k, JSON.valueToTree(v)));
        return entry;
    }

    /** 按条目数（200）与字节上限（256 KiB，预留外层）切分；单个条目本身超限时单独成批。 */
    private static List<List<byte[]>> chunks(List<byte[]> entries) {
        List<List<byte[]>> result = new ArrayList<>();
        List<byte[]> current = new ArrayList<>();
        int size = ENVELOPE_RESERVE;
        for (byte[] entry : entries) {
            if (!current.isEmpty() && (current.size() >= MAX_ENTRIES || size + entry.length + 1 > MAX_BATCH_BYTES)) {
                result.add(current);
                current = new ArrayList<>();
                size = ENVELOPE_RESERVE;
            }
            current.add(entry);
            size += entry.length + 1;
        }
        if (!current.isEmpty()) {
            result.add(current);
        }
        return result;
    }

    /** 拼一条批次报文 {@code {"id":...,"devices":[条目...]}}（条目已是 JSON 字节，直接拼接）。 */
    private static byte[] batch(String id, List<byte[]> entries) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(("{\"id\":" + JSON.valueToTree(id) + ",\"devices\":[")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                out.write(',');
            }
            out.writeBytes(entries.get(i));
        }
        out.writeBytes("]}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static byte[] bytes(JsonNode node) {
        try {
            return JSON.writeValueAsBytes(node);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
