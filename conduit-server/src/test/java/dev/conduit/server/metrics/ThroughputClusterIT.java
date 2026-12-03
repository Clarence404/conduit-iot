package dev.conduit.server.metrics;

import dev.conduit.server.metrics.ThroughputSampler.ThroughputView;
import dev.conduit.server.support.IntegrationTestBase;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnection;

import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 平台吞吐的全集群口径：两个采样器（模拟两个 server 实例）共用 Redis，任一方看到的都是合计。
 * 上下文里真实的采样器 bean 在每个用例前停掉（并移除它自己的明细），用例后再启动，避免它的明细混进合计。
 */
class ThroughputClusterIT extends IntegrationTestBase {

    private final AtomicLong now = new AtomicLong(1_000_000L);

    @Autowired
    private ThroughputSampler appSampler;

    @BeforeEach
    void stopAppSamplerAndClean() {
        appSampler.stop();
        cleanKeys();
    }

    @AfterEach
    void cleanAndRestartAppSampler() {
        cleanKeys();
        appSampler.start();
    }

    private void cleanKeys() {
        var keys = redis.keys("conduit:throughput:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    private ThroughputSampler sampler(MeterRegistry m, String id) {
        return new ThroughputSampler(m, now::get, redis, id);
    }

    private static void add(MeterRegistry m, int n) {
        m.counter("conduit.pipeline.processed", "type", "property").increment(n);
    }

    @Test
    void twoSamplersReportTheSum() {
        MeterRegistry m1 = new SimpleMeterRegistry();
        MeterRegistry m2 = new SimpleMeterRegistry();
        ThroughputSampler s1 = sampler(m1, "inst-a");
        ThroughputSampler s2 = sampler(m2, "inst-b");
        s1.sample();
        s2.sample();
        add(m1, 100);
        add(m2, 300);
        now.addAndGet(5_000);
        s1.sample();
        s2.sample();
        s1.sample(); // 让 s1 也读到 s2 的最新明细（同一时刻重复采样不影响累计）

        assertThat(s1.snapshot().ingestTotal()).isEqualTo(400);
        assertThat(s2.snapshot().ingestTotal()).isEqualTo(400);
        assertThat(s2.snapshot().ingestTps()).isEqualTo(80.0); // 20 + 60
    }

    @Test
    void tpsStaysNullWhenNoInstanceHasEnoughSamples() {
        ThroughputSampler s = sampler(new SimpleMeterRegistry(), "inst-a");
        s.sample();
        ThroughputView v = s.snapshot();
        assertThat(v.ingestTps()).isNull();
        assertThat(v.peakTps()).isNull();
    }

    @Test
    void unknownInstanceIsAbsentNotZero() {
        MeterRegistry m1 = new SimpleMeterRegistry();
        ThroughputSampler known = sampler(m1, "inst-a");
        known.sample();
        add(m1, 500);
        now.addAndGet(5_000);
        known.sample(); // inst-a 速率 100
        ThroughputSampler fresh = sampler(new SimpleMeterRegistry(), "inst-b");
        fresh.sample(); // inst-b 只采样过一次，速率未知
        assertThat(fresh.snapshot().ingestTps()).isEqualTo(100.0);
    }

    @Test
    void peakIsClusterWideAndOnlyGoesUp() {
        MeterRegistry m1 = new SimpleMeterRegistry();
        ThroughputSampler s1 = sampler(m1, "inst-a");
        s1.sample();
        add(m1, 1_000);
        now.addAndGet(5_000);
        s1.sample();
        assertThat(s1.snapshot().peakTps()).isEqualTo(200.0);
        now.addAndGet(5_000);
        s1.sample(); // 窗口内均速降到 100
        assertThat(s1.snapshot().ingestTps()).isEqualTo(100.0);
        assertThat(s1.snapshot().peakTps()).isEqualTo(200.0);
        assertThat(redis.getExpire(ThroughputSampler.PEAK_KEY)).isBetween(1L, ThroughputSampler.PEAK_TTL_SECONDS);
        // 另一个实例读到的是同一个峰值
        ThroughputSampler s2 = sampler(new SimpleMeterRegistry(), "inst-b");
        s2.sample();
        assertThat(s2.snapshot().peakTps()).isEqualTo(200.0);
    }

    @Test
    void indexAlwaysHasTtlAndStoppedInstanceLeavesTheSum() {
        MeterRegistry m1 = new SimpleMeterRegistry();
        ThroughputSampler s1 = sampler(m1, "inst-a");
        add(m1, 50);
        s1.sample();
        assertThat(redis.getExpire(ThroughputSampler.INSTANCES_KEY)).isBetween(1L, 30L);
        s1.stop(); // 正常停止移除本实例明细
        assertThat(redis.opsForHash().hasKey(ThroughputSampler.INSTANCES_KEY, "inst-a")).isFalse();
        ThroughputSampler s2 = sampler(new SimpleMeterRegistry(), "inst-b");
        s2.sample();
        assertThat(s2.snapshot().ingestTotal()).isZero();
    }

    @Test
    void staleEntryIsExcludedAndRemoved() {
        // 宕机实例残留的明细：采样时刻（Redis 服务端时钟）早于 30 秒前
        redis.opsForHash().put(ThroughputSampler.INSTANCES_KEY, "ghost", "1000|500.0|999|7");
        ThroughputSampler s = sampler(new SimpleMeterRegistry(), "inst-a");
        s.sample();
        ThroughputView v = s.snapshot();
        assertThat(v.ingestTotal()).isZero();
        assertThat(v.deadTotal()).isZero();
        assertThat(v.ingestTps()).isNull();
        assertThat(redis.opsForHash().hasKey(ThroughputSampler.INSTANCES_KEY, "ghost")).isFalse();
    }

    @Test
    void malformedEntryIsSkipped() {
        redis.opsForHash().put(ThroughputSampler.INSTANCES_KEY, "junk", "not-a-record");
        MeterRegistry m1 = new SimpleMeterRegistry();
        add(m1, 20);
        ThroughputSampler s = sampler(m1, "inst-a");
        s.sample();
        assertThat(s.snapshot().ingestTotal()).isEqualTo(20);
    }

    @Test
    void samplingNeverScansTheKeyspace() {
        redis.execute((RedisConnection c) -> {
            c.serverCommands().resetConfigStats();
            return null;
        });
        MeterRegistry m1 = new SimpleMeterRegistry();
        ThroughputSampler s = sampler(m1, "inst-a");
        s.sample();
        add(m1, 10);
        now.addAndGet(5_000);
        s.sample();
        Properties stats = redis.execute((RedisConnection c) -> c.serverCommands().info("commandstats"));
        assertThat(stats).isNotNull();
        assertThat(stats.stringPropertyNames()).noneMatch(k -> k.contains("cmdstat_scan"));
        assertThat(stats.stringPropertyNames()).noneMatch(k -> k.contains("cmdstat_keys"));
    }
}
