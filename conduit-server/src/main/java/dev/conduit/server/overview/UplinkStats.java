package dev.conduit.server.overview;

import dev.conduit.server.overview.HomeDtos.Point;
import dev.conduit.server.overview.HomeDtos.Uplink;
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
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    public static final long HOUR = 3_600_000L;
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

    /**
     * 上报量视图：近 24 小时与今天，多个租户时逐小时相加。Redis 不可用时抛 DataAccessException。
     *
     * @param dayStartHour 今天 0 点所在的小时（自 1970 年起的小时数）
     */
    public Uplink view(Collection<Long> tenants, long dayStartHour) {
        long hour = clock.millis() / HOUR;
        int done = (int) (hour - dayStartHour);
        // 从昨天 0 点读到当前小时，近 24 小时一定包含在内
        long first = dayStartHour - 24;
        List<Long> counts = new ArrayList<>(Collections.nCopies(done + 25, null));
        for (long tenant : tenants) {
            List<Long> one = read(tenant, first, done + 25);
            for (int i = 0; i < one.size(); i++) {
                if (one.get(i) != null) {
                    counts.set(i, one.get(i) + (counts.get(i) == null ? 0 : counts.get(i)));
                }
            }
        }
        List<Point> hours = new ArrayList<>();
        for (int i = done + 1; i < done + 25; i++) {
            hours.add(new Point((first + i) * HOUR, counts.get(i)));
        }
        List<Long> today = counts.subList(24, done + 25);
        Long doneToday = sumIfComplete(today.subList(0, done));
        Long yesterday = sumIfComplete(counts.subList(0, done));
        boolean comparable = done > 0 && doneToday != null && yesterday != null;
        return new Uplink(hours, sumOfCounted(today), comparable ? doneToday : null, comparable ? yesterday : null);
    }

    /** 有小时没统计到时为 null：不完整的合计不能拿来比较。 */
    private static Long sumIfComplete(List<Long> counts) {
        return counts.contains(null) ? null : Long.valueOf(counts.stream().mapToLong(Long::longValue).sum());
    }

    /** 统计到的小时的合计；全都没有时为 null。 */
    private static Long sumOfCounted(List<Long> counts) {
        return counts.stream().filter(Objects::nonNull).reduce(Long::sum).orElse(null);
    }

    private static String key(long tenantId, long hour) {
        return PREFIX + tenantId + ":" + hour;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
