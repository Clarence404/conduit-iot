package dev.conduit.collector;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.core.JsonGenerator;
import dev.conduit.collector.config.CollectorConfig;
import dev.conduit.collector.config.OpcUaConfig;
import dev.conduit.collector.modbus.ModbusDriver;
import dev.conduit.collector.opcua.Account;
import dev.conduit.collector.opcua.OpcUaDriver;
import dev.conduit.collector.poll.DeviceStatus;
import dev.conduit.collector.poll.Driver;
import dev.conduit.collector.poll.PollTask;
import dev.conduit.collector.poll.ReadResult;
import dev.conduit.collector.poll.StatusBoard;
import dev.conduit.collector.store.FileQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 采集程序的核心（V1.1-B，不含 MQTT 连接）：按平台下发的配置轮询设备（怎么读由各 {@link Driver} 负责），读到的数据先写本地再发给平台，
 * 平台确认后才删；向平台报告每台设备的读取情况；执行试读。
 *
 * <p>配置同样存在本地：平台连不上时重启，仍按上次的配置继续采集。
 */
public final class Collector implements AutoCloseable {

    /** 平台一条批量上报的上限：200 个条目、256 KB，留出外层的余量。 */
    private static final int MAX_ITEMS = 200;
    private static final int MAX_BYTES = 250_000;
    private static final long ACK_TIMEOUT_MILLIS = 30_000;
    private static final Logger log = LoggerFactory.getLogger(Collector.class);
    static final ObjectMapper JSON = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN).build();

    private final Uplink uplink;
    private final Path configFile;
    private final FileQueue queue;
    private final StatusBoard board = new StatusBoard();
    private final List<Driver> drivers;
    private final String batchPrefix = "c-" + Long.toString(System.currentTimeMillis(), 36) + "-";
    /** 报给平台的程序版本与支持的采集方式，平台据此判断要不要升级采集程序。 */
    private static final String VERSION = "1.1";
    private static final List<String> FEATURES = List.of("modbus", "opcua");
    private String reportedServers = "";
    private CollectorConfig config = CollectorConfig.EMPTY;
    private Map<String, String> codecs = Map.of();
    private boolean connected;
    private long batchSeq;
    private String inFlightId;
    private byte[] inFlight;
    private long inFlightAt;

    /**
     * @param dataDir 本地数据目录：没发出去的数据与配置
     * @param drivers 各种采集方式，见 {@link #drivers}
     */
    public Collector(Uplink uplink, Path dataDir, FileQueue queue, List<Driver> drivers) {
        this.drivers = List.copyOf(drivers);
        this.uplink = uplink;
        this.queue = queue;
        this.configFile = dataDir.resolve("config.json");
        if (Files.exists(configFile)) {
            try {
                apply(JSON.readValue(configFile.toFile(), CollectorConfig.class));
            } catch (IOException | RuntimeException e) {
                log.warn("Cannot read the saved configuration, waiting for the platform: {}", e.getMessage());
            }
        }
    }

    /**
     * 本程序支持的全部采集方式。
     *
     * @param gatewayKey 网关的 Key
     * @param accounts   现场配置的 OPC UA 账号
     */
    public static List<Driver> drivers(Path dataDir, String gatewayKey, Map<String, Account> accounts) {
        return List.of(new ModbusDriver(JSON), new OpcUaDriver(JSON, dataDir, gatewayKey, accounts));
    }

    // ---- 平台连接

    /** 连上平台且订阅已生效：取配置，并为当前读得到的设备报上线（平台不记得网关重连前的子设备状态）。 */
    public synchronized void onConnected() {
        connected = true;
        // 之前发出但没有收到确认的，立即重发
        inFlightAt = 0;
        requestConfig();
        presence("up/sub/login", board.online());
        reportStatus(true);
    }

    public synchronized void onDisconnected() {
        connected = false;
    }

    /** 问平台有没有新配置，带上现有版本；平台只在不同时回。 */
    public synchronized void requestConfig() {
        ObjectNode body = JSON.createObjectNode().put("method", "get");
        body.put("version", config.version());
        uplink.publish("up/collector", bytes(body));
    }

    /**
     * 处理平台发来的报文。
     *
     * @param suffix topic 在 {@code conduit/{pk}/{dk}/} 之后的部分
     */
    public void onMessage(String suffix, byte[] payload) {
        JsonNode root;
        try {
            root = JSON.readTree(payload);
        } catch (IOException e) {
            log.warn("Ignoring an unreadable message on {}", suffix);
            return;
        }
        switch (suffix) {
            case "down/sub/ack" -> acknowledged(root.path("id").asText());
            case "down/collector" -> {
                switch (root.path("method").asText()) {
                    case "config" -> received(root);
                    case "changed" -> requestConfig();
                    default -> {
                        if (drivers.stream().noneMatch(d -> d.request(root, r -> uplink.publish("up/collector", bytes(r))))) {
                            log.debug("Ignoring collector method {}", root.path("method").asText());
                        }
                    }
                }
            }
            default -> log.debug("Ignoring {}", suffix);
        }
    }

    // ---- 配置

    private synchronized void received(JsonNode root) {
        CollectorConfig next;
        try {
            next = JSON.treeToValue(root, CollectorConfig.class);
        } catch (JsonProcessingException | RuntimeException e) {
            // 平台给了这个版本不认识的内容（多半是程序太旧）：继续用现在的配置
            log.error("Cannot use the new configuration, keeping the current one; is this program too old? {}",
                    e.getMessage());
            return;
        }
        if (next.version() == null || next.version().equals(config.version())) {
            return;
        }
        try {
            Path tmp = configFile.resolveSibling("config.json.tmp");
            Files.write(tmp, JSON.writeValueAsBytes(next));
            Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Cannot save the configuration locally: {}", e.toString());
        }
        List<String> removed = board.online().stream()
                .filter(k -> !deviceKeys(next).contains(k)).toList();
        apply(next);
        presence("up/sub/logout", removed);
        reportStatus(true);
    }

    private void apply(CollectorConfig next) {
        config = next;
        Map<String, String> formats = new HashMap<>();
        next.products().forEach(p -> formats.put(p.productKey(), p.codec()));
        next.opcua().products().forEach(p -> formats.put(p.productKey(), p.codec()));
        codecs = formats;
        board.keepOnly(deviceKeys(next));
        drivers.forEach(d -> d.apply(next, this::onRead));
        log.info("Using configuration {}: {} devices", next.version(), deviceKeys(next).size());
    }

    private static List<String> deviceKeys(CollectorConfig c) {
        return Stream.concat(c.devices().stream().map(CollectorConfig.Device::deviceKey),
                c.opcua().devices().stream().map(OpcUaConfig.Device::deviceKey)).toList();
    }

    // ---- 数据

    private void onRead(PollTask<?> device, long at, ReadResult r) {
        if (!r.values().isEmpty()) {
            ObjectNode entry = JSON.createObjectNode().put("deviceKey", device.deviceKey()).put("ts", at);
            ObjectNode target = "flat-json".equals(codecs.get(device.productKey())) ? entry : entry.putObject("params");
            r.values().forEach((k, v) -> target.set(k, JSON.valueToTree(v)));
            try {
                queue.append(new String(bytes(entry), StandardCharsets.UTF_8));
            } catch (IOException e) {
                log.error("Cannot write to the local data directory, this reading is lost: {}", e.toString());
            }
        }
        StatusBoard.Change change = board.update(device.deviceKey(), r, at);
        if (change == StatusBoard.Change.NONE) {
            return;
        }
        synchronized (this) {
            if (change == StatusBoard.Change.WENT_ONLINE) {
                log.info("Device {} is readable", device.deviceKey());
                presence("up/sub/login", List.of(device.deviceKey()));
            } else if (change == StatusBoard.Change.WENT_OFFLINE) {
                log.warn("Device {} cannot be read: {}", device.deviceKey(), r.error());
                presence("up/sub/logout", List.of(device.deviceKey()));
            }
        }
    }

    /** 报子设备上下线。没连上平台时不发：连上后按当时的情况统一报。 */
    private void presence(String suffix, List<String> deviceKeys) {
        if (!connected || deviceKeys.isEmpty()) {
            return;
        }
        for (int from = 0; from < deviceKeys.size(); from += MAX_ITEMS) {
            ObjectNode body = JSON.createObjectNode();
            ArrayNode devices = body.putArray("devices");
            deviceKeys.subList(from, Math.min(deviceKeys.size(), from + MAX_ITEMS)).forEach(devices::add);
            uplink.publish(suffix, bytes(body));
        }
    }

    /**
     * 发一批本地数据，由驱动线程反复调用。同一时间只有一批在等确认：没确认就按原样重发，顺序不乱。
     *
     * @return 是否发出了一批
     */
    public synchronized boolean send(long now) throws IOException {
        if (!connected || inFlight != null && now - inFlightAt < ACK_TIMEOUT_MILLIS) {
            return false;
        }
        if (inFlight == null) {
            List<String> entries = queue.peek(MAX_ITEMS, MAX_BYTES);
            if (entries.isEmpty()) {
                return false;
            }
            inFlightId = batchPrefix + ++batchSeq;
            inFlight = ("{\"id\":\"" + inFlightId + "\",\"devices\":[" + String.join(",", entries) + "]}")
                    .getBytes(StandardCharsets.UTF_8);
        }
        inFlightAt = now;
        return uplink.publish("up/sub/property", inFlight);
    }

    private synchronized void acknowledged(String id) {
        if (inFlight == null || !id.equals(inFlightId)) {
            return;
        }
        inFlight = null;
        try {
            queue.commit();
        } catch (IOException e) {
            // 位置没记下来只会在重启后重发，平台按设备与时间覆盖
            log.warn("Cannot save the sending position: {}", e.toString());
        }
    }

    // ---- 状态

    /** 报告读取情况。 */
    public synchronized void reportStatus(boolean force) {
        if (!connected) {
            return;
        }
        ObjectNode running = JSON.createObjectNode();
        drivers.forEach(d -> d.report(running));
        String servers = running.toString();
        if (!force && !board.changed() && servers.equals(reportedServers)) {
            return;
        }
        ObjectNode body = JSON.createObjectNode().put("method", "status");
        body.put("version", config.version());
        body.put("pendingBytes", queue.pendingBytes()).put("droppedBytes", queue.droppedBytes());
        body.put("program", VERSION);
        FEATURES.forEach(body.putArray("features")::add);
        body.setAll(running);
        ArrayNode items = body.putArray("devices");
        board.snapshot().forEach((key, s) -> {
            ObjectNode n = items.addObject().put("deviceKey", key).put("online", s.online()).put("lastAt", s.lastAt());
            if (s.lastOkAt() > 0) {
                n.put("lastOkAt", s.lastOkAt());
            }
            if (s.error() != null) {
                n.put("error", s.error().name());
            }
            if (!s.pointErrors().isEmpty()) {
                ArrayNode bad = n.putArray("badPoints");
                ObjectNode reasons = n.putObject("pointErrors");
                s.pointErrors().forEach((point, error) -> {
                    bad.add(point);
                    reasons.put(point, error.name());
                });
            }
        });
        if (uplink.publish("up/collector", bytes(body))) {
            board.reported();
            reportedServers = servers;
        }
    }

    private static byte[] bytes(JsonNode node) {
        try {
            return JSON.writeValueAsBytes(node);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 当前配置的版本，没有为 null。 */
    public synchronized String version() {
        return config.version();
    }

    @Override
    public synchronized void close() {
        drivers.forEach(Driver::close);
    }

    /** 供测试查看某台设备的读取情况。 */
    DeviceStatus status(String deviceKey) {
        return board.snapshot().get(deviceKey);
    }
}
