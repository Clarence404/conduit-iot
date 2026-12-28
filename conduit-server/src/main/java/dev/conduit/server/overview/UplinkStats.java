package dev.conduit.server.overview;

import dev.conduit.server.telemetry.TelemetryPoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 每个租户每小时的上报条数，供首页看趋势。入库成功后按批累加到 Redis，一批一次往返。
 *
 * <p>近似数：消息重投时同一条可能多算，不能用于计费。计数失败只记日志，绝不影响入库。
 * 另记一个「从哪个小时开始统计」：之前的小时是「没有统计」（null），之后没有键的小时才是真的 0 条。
 */
@Component
public class UplinkStats {

    static final String PREFIX = "conduit:stats:uplink:";
    static final String SINCE = PREFIX + "since";
    static final long HOUR = 3_600_000L;
    private static final Duration KEEP = Duration.ofDays(3);
    private static final long WARN_INTERVAL = 600_000;
    private static final Logger log = LoggerFactory.getLogger(UplinkStats.class);

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final AtomicLong warnedAt = new AtomicLong();

    public UplinkStats(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    /** 累加一批已入库的数据，算在当前小时。任何失败都不抛出。 */
    public void record(List<TelemetryPoint> points) {
        if (points.isEmpty()) {
            return;
        }
        try {
            long hour = clock.millis() / HOUR;
            Map<Long, Long> byTenant = points.stream()
                    .collect(Collectors.groupingBy(TelemetryPoint::tenantId, Collectors.counting()));
            redis.executePipelined((RedisCallback<Object>) c -> {
                c.stringCommands().setNX(bytes(SINCE), bytes(Long.toString(hour)));
                byTenant.forEach((tenant, n) -> {
                    byte[] key = bytes(key(tenant, hour));
                    c.stringCommands().incrBy(key, n);
                    c.keyCommands().expire(key, KEEP.toSeconds());
                });
                return null;
            });
        } catch (RuntimeException e) {
            long now = clock.millis();
            long last = warnedAt.get();
            if (now - last >= WARN_INTERVAL && warnedAt.compareAndSet(last, now)) {
                log.warn("Uplink statistics not recorded: {}", e.toString());
            }
        }
    }

    /**
     * 读取连续若干小时的条数。
     *
     * @param firstHour 第一个小时（自 1970 年起的小时数）
     * @return 与小时一一对应；还没有开始统计的小时为 null
     */
    public List<Long> read(long tenantId, long firstHour, int hours) {
        List<String> keys = new ArrayList<>();
        keys.add(SINCE);
        for (int i = 0; i < hours; i++) {
            keys.add(key(tenantId, firstHour + i));
        }
        List<String> values = redis.opsForValue().multiGet(keys);
        String since = values.getFirst();
        List<Long> result = new ArrayList<>();
        for (int i = 0; i < hours; i++) {
            String v = values.get(i + 1);
            boolean counted = since != null && firstHour + i >= Long.parseLong(since);
            result.add(v != null ? Long.valueOf(v) : counted ? 0L : null);
        }
        return result;
    }

    private static String key(long tenantId, long hour) {
        return PREFIX + tenantId + ":" + hour;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
