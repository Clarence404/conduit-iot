package dev.conduit.server.metrics;

import dev.conduit.server.metrics.ThroughputSampler.ThroughputView;
import dev.conduit.server.support.IntegrationTestBase;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** 平台吞吐的全集群口径：两个采样器（模拟两个 server 实例）共用 Redis，任一方看到的都是合计。 */
class ThroughputClusterIT extends IntegrationTestBase {

    private final AtomicLong now = new AtomicLong(1_000_000L);

    @BeforeEach
    @AfterEach
    void cleanKeys() {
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
        // 另一个实例读到的是同一个峰值
        ThroughputSampler s2 = sampler(new SimpleMeterRegistry(), "inst-b");
        s2.sample();
        assertThat(s2.snapshot().peakTps()).isEqualTo(200.0);
    }

    @Test
    void instanceEntryExpiresAndLeavesTheSum() {
        MeterRegistry m1 = new SimpleMeterRegistry();
        ThroughputSampler s1 = sampler(m1, "inst-a");
        add(m1, 50);
        s1.sample();
        assertThat(redis.getExpire("conduit:throughput:inst:inst-a")).isBetween(1L, 30L);
        redis.delete("conduit:throughput:inst:inst-a");
        ThroughputSampler s2 = sampler(new SimpleMeterRegistry(), "inst-b");
        s2.sample();
        assertThat(s2.snapshot().ingestTotal()).isZero();
    }
}
