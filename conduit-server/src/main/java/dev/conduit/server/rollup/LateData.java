package dev.conduit.server.rollup;

import dev.conduit.common.redis.LuaScripts;
import dev.conduit.server.telemetry.TelemetryPoint;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 记下「哪台设备的哪一天又写入了数据」。这些设备的那一天在重算之前按原始数据显示，不会显示旧的汇总。
 *
 * <p>存 Redis（每天一个 hash，设备 Key → 写入次数），不存 PostgreSQL：入库本来就依赖 Redis，不能再因为 PostgreSQL 故障停下。
 *
 * <p><b>先写时序库、后登记、再确认消息</b>：反过来的话，重算可能发生在登记之后、数据写入之前，登记被清掉而数据没算进去。
 * 登记失败时抛异常，由调用方重试整批。
 */
@Component
public class LateData {

    static final String PREFIX = "conduit:rollup:late:";
    /** 早于这个时刻开始计算的汇总一律作废重算。恢复备份后由恢复脚本写入，也可以人工写入当前毫秒数来全部重建。 */
    static final String REBUILD_BEFORE = "conduit:rollup:rebuild-before";
    private static final Duration TTL = Duration.ofDays(40);
    /** 超过保留期的数据查不到，不必登记。 */
    private static final int MAX_DAYS = 32;
    private static final RedisScript<Long> CLEAR = LuaScripts.load("redis/rollup-late-clear.lua", Long.class);

    private final StringRedisTemplate redis;
    private final Clock clock;

    public LateData(StringRedisTemplate redis, Clock clock) {
        this.redis = redis;
        this.clock = clock;
    }

    /** 登记刚写入的一批数据中属于今天以前的部分；通常一条都没有，不访问 Redis。 */
    public void written(List<TelemetryPoint> points) {
        long today = RollupTime.dayStart(RollupTime.dayOf(clock.millis()));
        long oldest = today - MAX_DAYS * RollupTime.DAY;
        Map<Long, Set<String>> late = null;
        for (TelemetryPoint p : points) {
            if (p.ts() < today && p.ts() >= oldest) {
                late = late == null ? new LinkedHashMap<>() : late;
                late.computeIfAbsent(RollupTime.dayOf(p.ts()), d -> new HashSet<>()).add(p.deviceKey());
            }
        }
        if (late == null) {
            return;
        }
        Map<Long, Set<String>> marks = late;
        redis.executePipelined((RedisCallback<Object>) c -> {
            marks.forEach((day, devices) -> {
                byte[] key = bytes(PREFIX + day);
                devices.forEach(d -> c.hashCommands().hIncrBy(key, bytes(d), 1));
                c.keyCommands().expire(key, TTL.toSeconds());
            });
            return null;
        });
    }

    /** 这台设备在给定的日子里，哪些天有还没重算的数据。 */
    Set<Long> pending(String deviceKey, List<Long> days) {
        List<Object> marks = redis.executePipelined((RedisCallback<Object>) c -> {
            days.forEach(d -> c.hashCommands().hGet(bytes(PREFIX + d), bytes(deviceKey)));
            return null;
        });
        Set<Long> result = new HashSet<>();
        for (int i = 0; i < days.size(); i++) {
            if (marks.get(i) != null) {
                result.add(days.get(i));
            }
        }
        return result;
    }

    /** 某一天要重算的设备及其登记次数，最多 limit 台。 */
    Map<String, String> take(long day, int limit) {
        Map<String, String> result = new LinkedHashMap<>();
        try (Cursor<Map.Entry<Object, Object>> scan = redis.opsForHash().scan(PREFIX + day,
                ScanOptions.scanOptions().count(limit).build())) {
            while (scan.hasNext() && result.size() < limit) {
                Map.Entry<Object, Object> e = scan.next();
                result.put((String) e.getKey(), (String) e.getValue());
            }
        }
        return result;
    }

    /** 某一天有多少台设备等着重算。 */
    long count(long day) {
        return redis.opsForHash().size(PREFIX + day);
    }

    /** 重算完成后清除登记；期间又有新写入（次数变了）的保留，下一轮再算。 */
    void done(long day, Map<String, String> taken) {
        List<String> args = new ArrayList<>(taken.size() * 2);
        taken.forEach((device, times) -> {
            args.add(device);
            args.add(times);
        });
        redis.execute(CLEAR, List.of(PREFIX + day), args.toArray());
    }

    /** 开始计算一整天之前清掉已有登记：登记都在数据写入之后，这些数据接下来一定会算到。 */
    void clear(long day) {
        redis.delete(PREFIX + day);
    }

    /** {@link #REBUILD_BEFORE} 的值，没有为 0。 */
    long rebuildBefore() {
        String v = redis.opsForValue().get(REBUILD_BEFORE);
        try {
            return v == null ? 0 : Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
