package dev.conduit.server.presence;

import dev.conduit.common.message.UplinkVia;
import org.springframework.data.redis.core.ZSetOperations;
import java.util.HashSet;
import java.util.Set;
import dev.conduit.common.redis.LuaScripts;
import dev.conduit.common.redis.RedisHashes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 设备在线状态的 Redis 存储（hash：online / since / clientIp / source / lastSeen / via）。写入通过 Lua 脚本保证原子与乱序保护，
 * 由流水线的 {@link PresenceHandler}（EMQX 上下线事件）与 {@link dev.conduit.server.pipeline.PipelineProcessor}（上报数据）写入，
 * REST 查询设备在线状态时读取。
 * <p>
 * 状态有两个来源，可信度不同：
 * <ul>
 *   <li><b>事件</b>（{@link #apply}）：EMQX 的 connected_at / disconnected_at，时间来自 EMQX 时钟，是权威来源。
 *       只接受 {@code eventTime >= since} 的事件（since 是唯一的乱序保护，旧事件后到不会覆盖新状态）。</li>
 *   <li><b>数据</b>（{@link #applyData}）：设备上报数据说明它在线，用来补偿「设备在 transport 订阅之前就已连接、
 *       没有收到连接事件」。时间是 transport 主机的接收时间，与 EMQX 时钟不同源，所以<b>数据永远不推进 since</b>：
 *       已在线时不改任何状态（只记 lastSeen）；离线时只有数据时间超过 {@code since + 宽限期} 才翻转为在线。</li>
 * </ul>
 * 另有来源维度 {@code via}（V0.4-D）：{@code direct}（设备自己连 MQTT）或 {@code gateway:{网关 deviceKey}}（经网关）。
 * 上线按上述规则生效并记下自己的 via；下线事件只撤销同 via 的在线状态（记录已离线时按 since 规则照常），
 * 因此直连断开不会下线正由网关承载的设备，反之亦然。旧记录没有 via，按 direct 处理。
 */
@Component
public class PresenceStore {

    private static final Logger log = LoggerFactory.getLogger(PresenceStore.class);

    /**
     * 数据让离线设备重新上线所需超过的宽限期（毫秒）。断连事件前后设备仍可能有在途数据，且 transport 与 EMQX
     * 时钟存在偏差，宽限期内（含边界）的数据不会让刚断连的设备复活。所有者接受 10 秒。
     */
    public static final long DATA_ONLINE_GRACE_MILLIS = 10_000L;

    /** 在线来源：设备自己连 MQTT。 */
    public static final String VIA_DIRECT = "direct";

    /** 在线来源：设备用 HTTP 上报（V1.1-A）。没有连接，超过产品设置的时间没有上报即离线，不能下发。 */
    public static final String VIA_HTTP = UplinkVia.HTTP;

    /** 在线来源：设备用 CoAP 上报（V1.1-D），规则与 HTTP 相同。 */
    public static final String VIA_COAP = UplinkVia.COAP;

    /** HTTP 与 CoAP 设备的离线时刻（zset：成员为设备 Key，分值为毫秒），每次上报推后，到期由 {@link HttpPresenceSweeper} 处理。 */
    static final String HTTP_DEADLINES = "conduit:presence:http";

    /** 在线来源：经网关（网关 deviceKey 为 gwDk）。 */
    public static String viaGateway(String gwDk) {
        return VIA_GATEWAY_PREFIX + gwDk;
    }

    /** 经网关来源的前缀。 */
    private static final String VIA_GATEWAY_PREFIX = "gateway:";

    /**
     * 来源对应的网关 deviceKey（V0.4-D 下行路由用）：{@code gateway:{gwDk}} 返回 gwDk；直连、空值或前缀后为空返回 null。
     */
    public static String gatewayKeyOf(String via) {
        if (via == null || !via.startsWith(VIA_GATEWAY_PREFIX) || via.length() == VIA_GATEWAY_PREFIX.length()) {
            return null;
        }
        return via.substring(VIA_GATEWAY_PREFIX.length());
    }

    /**
     * 一台设备在一批数据里的最新接收时间与来源。
     *
     * @param ts  数据接收时间（毫秒，transport 时钟）
     * @param via 数据来源：{@link #VIA_DIRECT}、{@link #viaGateway}、{@link #VIA_HTTP} 或 {@link #VIA_COAP}
     * @param offlineAt 到这时还没有新的上报就算离线（毫秒），只用于 HTTP 与 CoAP；其他来源为 0
     */
    public record DataSeen(long ts, String via, long offlineAt) {

        /** 有连接的来源，离线由断开事件判断。 */
        public DataSeen(long ts, String via) {
            this(ts, via, 0);
        }
    }

    /** 文本型脚本源（见 {@link LuaScripts}）：批量路径按设备逐条取 SHA1，不能每次回 jar 检查资源。 */
    private static final RedisScript<Long> APPLY = LuaScripts.load("redis/presence-apply.lua", Long.class);
    /** 脚本源码：批量路径每批 SCRIPT LOAD 一次。 */
    private static final byte[] SCRIPT_BYTES = APPLY.getScriptAsString().getBytes(StandardCharsets.UTF_8);
    private static final String SCRIPT_SHA1 = APPLY.getSha1();

    private final StringRedisTemplate redis;

    public PresenceStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 设备在线状态的 Redis key。 */
    public static String key(String deviceKey) {
        return "conduit:presence:" + deviceKey;
    }

    /**
     * 应用一次 EMQX 上下线事件（来源 event）。若 Redis 中已有更晚的事件（since 大于 eventTime）则忽略，
     * 防止快速断连重连时旧事件后到覆盖新状态；例外：当前记录由数据推断（source=data）时 since 不可信，事件总是生效。
     * 上线事件的 clientIp 为空时保留原有 IP，下线事件按传入值写入。
     *
     * 下线事件只撤销同来源的在线状态：记录在线且 via 不同时被忽略。
     *
     * @param via 事件来源：{@link #VIA_DIRECT} 或 {@link #viaGateway}
     * @return 是否真正写入（false 表示事件过期被丢弃，或下线事件来源与当前在线来源不同）
     */
    public boolean apply(String deviceKey, boolean online, long eventTime, String clientIp, String via) {
        return run(deviceKey, online, eventTime, clientIp == null ? "" : clientIp, "event", via);
    }

    /** 直连来源的 {@link #apply(String, boolean, long, String, String)}。 */
    public boolean apply(String deviceKey, boolean online, long eventTime, String clientIp) {
        return apply(deviceKey, online, eventTime, clientIp, VIA_DIRECT);
    }

    /**
     * 根据设备上报的数据把设备标记为在线（来源 data），ts 为 transport 接收时间。数据永远不推进 since：
     * 没有记录 → 置在线、since=ts；已在线 → 不改状态（只刷新 lastSeen）；已离线 → 仅当 {@code ts > since + 宽限期}
     * （见 {@link #DATA_ONLINE_GRACE_MILLIS}）才翻转为在线并令 since=ts。不会改动 clientIp。
     *
     * 创建记录或复活时 via 取 {@code via}；已在线时不改 via。
     *
     * @return 是否改变了在线状态（false 表示无变化或被宽限期挡下）
     */
    public boolean applyData(String deviceKey, long ts, String via) {
        return run(deviceKey, true, ts, "", "data", via);
    }

    /** 直连来源的 {@link #applyData(String, long, String)}。 */
    public boolean applyData(String deviceKey, long ts) {
        return applyData(deviceKey, ts, VIA_DIRECT);
    }

    /**
     * 批量版 {@link #applyData}：一次 pipeline 往返处理多台设备，语义与逐个调用相同。
     *
     * @param lastSeenByDevice deviceKey → 数据接收时间（毫秒）与来源
     */
    public void applyDataBatch(Map<String, DataSeen> lastSeenByDevice) {
        if (lastSeenByDevice.isEmpty()) {
            return;
        }
        byte[] grace = Long.toString(DATA_ONLINE_GRACE_MILLIS).getBytes(StandardCharsets.UTF_8);
        // 每批只 SCRIPT LOAD 一次，之后全部 EVALSHA。原先是每台设备一次 EVAL 并附带完整脚本源码
        // （约 1.9KB），600 台设备即每批约 1.1MB 冗余传输，且每批还要从 jar 重新读一遍资源文件。
        // 这笔开销与批大小无关、只与设备数有关，是流水线每批固定成本的主要来源之一。
        // pipeline 内无法按 NOSCRIPT 回退到 EVAL，所以先在 pipeline 外加载（幂等）。
        redis.execute((RedisCallback<String>) c -> c.scriptingCommands().scriptLoad(SCRIPT_BYTES));
        // 先记离线时刻、再置在线：中途失败时宁可多核对一次，也不能留下一台永远在线的
        recordHttpDeadlines(lastSeenByDevice);
        List<Object> results = redis.executePipelined((RedisCallback<Object>) connection -> {
            lastSeenByDevice.forEach((dk, seen) -> connection.scriptingCommands().evalSha(SCRIPT_SHA1,
                    ReturnType.INTEGER, 1,
                    key(dk).getBytes(StandardCharsets.UTF_8), "true".getBytes(StandardCharsets.UTF_8),
                    Long.toString(seen.ts()).getBytes(StandardCharsets.UTF_8), new byte[0],
                    "data".getBytes(StandardCharsets.UTF_8), grace,
                    (seen.via() == null ? VIA_DIRECT : seen.via()).getBytes(StandardCharsets.UTF_8)));
            return null;
        });
        logDataBatch(lastSeenByDevice, results);
    }

    private void recordHttpDeadlines(Map<String, DataSeen> lastSeenByDevice) {
        Set<ZSetOperations.TypedTuple<String>> deadlines = new HashSet<>();
        lastSeenByDevice.forEach((dk, seen) -> {
            if (seen.offlineAt() > 0) {
                deadlines.add(ZSetOperations.TypedTuple.of(dk, (double) seen.offlineAt()));
            }
        });
        if (!deadlines.isEmpty()) {
            redis.opsForZSet().add(HTTP_DEADLINES, deadlines);
        }
    }

    /**
     * 记录数据批量上线的结果：DEBUG 一行（设备数与实际改变在线状态的数量）；TRACE 逐设备列出 applied / ignored。
     * 脚本返回 1 表示改变了在线状态，与执行顺序（即 map 迭代顺序）一一对应。
     */
    private static void logDataBatch(Map<String, DataSeen> lastSeenByDevice, List<Object> results) {
        if (!log.isDebugEnabled()) {
            return;
        }
        long applied = results.stream().filter(r -> r instanceof Long n && n == 1L).count();
        log.debug("Presence data batch: devices={} applied={} ignored={} source=data", lastSeenByDevice.size(),
                applied, lastSeenByDevice.size() - applied);
        if (log.isTraceEnabled()) {
            int i = 0;
            for (Map.Entry<String, DataSeen> e : lastSeenByDevice.entrySet()) {
                boolean changed = i < results.size() && results.get(i) instanceof Long n && n == 1L;
                log.trace("Presence data: deviceKey={} ts={} via={} {}", e.getKey(), e.getValue().ts(), e.getValue().via(),
                        changed ? "applied" : "ignored");
                i++;
            }
        }
    }

    /** 执行 Lua 脚本并在 DEBUG 记录这次事件/数据是被应用还是被忽略（过期或无变化）。 */
    private boolean run(String deviceKey, boolean online, long time, String clientIp, String source, String via) {
        String v = via == null ? VIA_DIRECT : via;
        Long applied = redis.execute(APPLY, List.of(key(deviceKey)), Boolean.toString(online), Long.toString(time),
                clientIp, source, Long.toString(DATA_ONLINE_GRACE_MILLIS), v);
        boolean changed = applied != null && applied == 1L;
        log.debug("Presence {}: deviceKey={} online={} time={} source={} via={}", changed ? "applied" : "ignored",
                deviceKey, online, time, source, v);
        return changed;
    }


    /** 查询单个设备的在线状态；从未收到过上下线事件时为 empty。 */
    public Optional<Presence> get(String deviceKey) {
        return Optional.ofNullable(toPresence(redis.opsForHash().entries(key(deviceKey))));
    }

    /** 管道批量查询（用于设备列表）；返回结果只包含有状态记录的设备，没有记录的设备不在 map 中。 */
    public Map<String, Presence> getAll(List<String> deviceKeys) {
        if (deviceKeys.isEmpty()) {
            return Map.of();
        }
        List<String[]> rows = RedisHashes.read(redis, deviceKeys.stream().map(PresenceStore::key).toList(),
                "online", "since", "clientIp", "via");
        Map<String, Presence> presence = new LinkedHashMap<>();
        for (int i = 0; i < deviceKeys.size(); i++) {
            String[] r = rows.get(i);
            if (r[0] != null && r[1] != null) {
                presence.put(deviceKeys.get(i), new Presence(Boolean.parseBoolean(r[0]), Long.parseLong(r[1]),
                        r[2] == null ? "" : r[2], r[3] == null ? VIA_DIRECT : r[3]));
            }
        }
        return presence;
    }

    /** 删除设备的在线状态记录（设备被删除时清理）。 */
    public void delete(String deviceKey) {
        redis.delete(key(deviceKey));
    }

    /** Redis hash 转 Presence；hash 为空或不存在返回 null。 */
    private static Presence toPresence(Map<Object, Object> hash) {
        if (hash == null || hash.isEmpty()) {
            return null;
        }
        return new Presence(
                Boolean.parseBoolean((String) hash.get("online")),
                Long.parseLong((String) hash.get("since")),
                (String) hash.getOrDefault("clientIp", ""),
                (String) hash.getOrDefault("via", VIA_DIRECT));
    }
}
