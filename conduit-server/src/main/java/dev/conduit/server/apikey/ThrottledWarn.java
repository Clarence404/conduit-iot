package dev.conduit.server.apikey;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 按键限频的 WARN 闸门（V0.7-A）：同一个键 60 秒内只放行一次，用于认证失败、最后使用时间写入失败、限流与审计异常等
 * 「每分钟最多一条」的日志。键由调用方给出（如认证失败原因），数量有限，不做淘汰。
 */
public final class ThrottledWarn {

    private static final long INTERVAL_MILLIS = 60_000;
    private static final long NEVER = Long.MIN_VALUE;

    private final Clock clock;
    private final ConcurrentHashMap<String, AtomicLong> last = new ConcurrentHashMap<>();

    public ThrottledWarn(Clock clock) {
        this.clock = clock;
    }

    /**
     * 是否可以为该键再记一条 WARN。
     *
     * @return 该键第一次调用或距上次返回 true 已满 60 秒时为 true（并发调用中只有一个得到 true）
     */
    public boolean tryAcquire(String key) {
        AtomicLong slot = last.computeIfAbsent(key, k -> new AtomicLong(NEVER));
        long now = clock.millis();
        while (true) {
            long prev = slot.get();
            if (prev != NEVER && now - prev < INTERVAL_MILLIS) {
                return false;
            }
            if (slot.compareAndSet(prev, now)) {
                return true;
            }
        }
    }
}
