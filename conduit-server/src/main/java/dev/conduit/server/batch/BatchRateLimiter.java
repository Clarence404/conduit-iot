package dev.conduit.server.batch;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 批量任务的本机限速（V0.4-A3 spec 5.2 第 8 步、5.4）：每个任务一个令牌桶，每秒补充「有效速率」个令牌，桶容量也是有效速率
 * （突发不超过一秒的量；容量至少 1）。
 * <p><b>同租户按比例分配</b>：本机持有的同一租户全部运行中任务的速率之和超过 {@code maxRatePerTenant} 时，
 * 各任务的有效速率 = 上限 × 本任务速率 ÷ 速率之和（例：10 + 50、上限 50 → 约 8.3 + 41.7）。只按本机分配，不做跨实例
 * 精确限速：同一租户的任务分散在多个实例上时，合计最多为「实例数 × 上限」（spec 5.4，避免引入 Redis 计数）。
 * <p>每个执行器实例一个对象（不是 Spring 单例）。时间由调用方以毫秒传入，便于测试。线程安全：分配与取令牌可在不同线程。
 */
public final class BatchRateLimiter {

    private final int maxRatePerTenant;
    private final Map<Long, Bucket> buckets = new ConcurrentHashMap<>();

    /**
     * @param maxRatePerTenant 本机同租户任务合计的每秒台数上限
     */
    public BatchRateLimiter(int maxRatePerTenant) {
        if (maxRatePerTenant <= 0) {
            throw new IllegalArgumentException("maxRatePerTenant must be positive");
        }
        this.maxRatePerTenant = maxRatePerTenant;
    }

    /**
     * 参与分配的一个运行中任务。
     *
     * @param jobId    任务 id
     * @param tenantId 租户 id
     * @param rate     任务配置的每秒台数
     */
    public record Demand(long jobId, long tenantId, int rate) {
    }

    /**
     * 按本机当前运行中的任务重新计算各任务的有效速率；不在列表中的任务删除其令牌桶（已不持有或不再运行）。
     * 已有令牌桶保留剩余令牌（截到新的容量），新任务的桶以满桶开始。
     *
     * @param demands 本机持有的、状态为 RUNNING 的任务
     * @param nowMillis 当前时刻（毫秒）
     */
    public synchronized void allocate(Iterable<Demand> demands, long nowMillis) {
        Map<Long, Integer> tenantSum = new HashMap<>();
        Map<Long, Demand> byJob = new HashMap<>();
        for (Demand d : demands) {
            byJob.put(d.jobId(), d);
            tenantSum.merge(d.tenantId(), Math.max(d.rate(), 0), Integer::sum);
        }
        buckets.keySet().removeIf(id -> !byJob.containsKey(id));
        for (Demand d : byJob.values()) {
            double effective = effectiveRate(d.rate(), tenantSum.get(d.tenantId()), maxRatePerTenant);
            buckets.compute(d.jobId(), (id, b) -> {
                if (b == null) {
                    return new Bucket(effective, Math.max(1.0, effective), nowMillis);
                }
                b.refill(nowMillis);
                b.rate = effective;
                b.tokens = Math.min(b.tokens, b.capacity());
                return b;
            });
        }
    }

    /**
     * 有效速率：同租户合计不超过上限时为任务自身速率，否则按比例缩小。
     *
     * @param rate      任务速率
     * @param tenantSum 本机同租户运行中任务的速率之和
     * @param cap       租户上限
     */
    static double effectiveRate(int rate, int tenantSum, int cap) {
        if (rate <= 0) {
            return 0;
        }
        if (tenantSum <= cap) {
            return rate;
        }
        return (double) cap * rate / tenantSum;
    }

    /**
     * 取至多 {@code want} 个令牌（只取整数个，补充后按实际可用量给出）。没有分配过的任务返回 0。
     *
     * @return 实际取到的令牌数
     */
    public synchronized int acquire(long jobId, int want, long nowMillis) {
        Bucket b = buckets.get(jobId);
        if (b == null || want <= 0) {
            return 0;
        }
        b.refill(nowMillis);
        int granted = (int) Math.min(want, Math.floor(b.tokens + 1e-9));
        if (granted <= 0) {
            return 0;
        }
        b.tokens -= granted;
        return granted;
    }

    /** 退回未用掉的令牌（取到后实际可开始的设备不足时），不超过桶容量。 */
    public synchronized void refund(long jobId, int n) {
        Bucket b = buckets.get(jobId);
        if (b != null && n > 0) {
            b.tokens = Math.min(b.capacity(), b.tokens + n);
        }
    }

    /** 某任务当前的有效速率（测试与诊断用），没有分配过为 0。 */
    public synchronized double rateOf(long jobId) {
        Bucket b = buckets.get(jobId);
        return b == null ? 0 : b.rate;
    }

    /** 一个任务的令牌桶：容量等于每秒速率（至少 1，按比例分到不足 1 台 / 秒的任务也能逐台前进）。 */
    private static final class Bucket {
        double rate;
        double tokens;
        long lastMillis;

        Bucket(double rate, double tokens, long lastMillis) {
            this.rate = rate;
            this.tokens = tokens;
            this.lastMillis = lastMillis;
        }

        double capacity() {
            return Math.max(1.0, rate);
        }

        void refill(long nowMillis) {
            if (nowMillis > lastMillis) {
                tokens = Math.min(capacity(), tokens + rate * (nowMillis - lastMillis) / 1000.0);
                lastMillis = nowMillis;
            }
        }
    }
}
