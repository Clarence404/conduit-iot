package dev.conduit.server.metrics;

import dev.conduit.server.metrics.ThroughputSampler.ThroughputView;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 吞吐采样器：速率由两次采样的差值算出，采样不足时必须是 null 而不是 0。 */
class ThroughputSamplerTest {

    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final ThroughputSampler sampler = new ThroughputSampler(meters, now::get);

    /** 推进时钟并采样一次。 */
    private void tick(long millis) {
        now.addAndGet(millis);
        sampler.sample();
    }

    private void ingest(int n) {
        meters.counter("conduit.pipeline.processed", "type", "property").increment(n);
    }

    @Test
    void 没有采样时速率未知而不是零() {
        ThroughputView v = sampler.snapshot();
        assertThat(v.ingestTps()).isNull();
        assertThat(v.peakTps()).isNull();
        assertThat(v.ingestTotal()).isZero();
    }

    @Test
    void 只采样一次仍然未知() {
        sampler.sample();
        assertThat(sampler.snapshot().ingestTps()).isNull();
    }

    @Test
    void 两次采样之间的增量除以耗时得到速率() {
        sampler.sample();
        ingest(500);
        tick(5_000);
        ThroughputView v = sampler.snapshot();
        assertThat(v.ingestTps()).isEqualTo(100.0);
        assertThat(v.ingestTotal()).isEqualTo(500);
    }

    @Test
    void 真实的零流量速率是零而不是未知() {
        sampler.sample();
        tick(5_000);
        assertThat(sampler.snapshot().ingestTps()).isEqualTo(0.0);
    }

    @Test
    void 峰值保留历史最高值() {
        sampler.sample();
        ingest(1_000);
        tick(5_000);
        assertThat(sampler.snapshot().ingestTps()).isEqualTo(200.0);
        tick(5_000);
        ThroughputView v = sampler.snapshot();
        assertThat(v.ingestTps()).isEqualTo(100.0);
        assertThat(v.peakTps()).isEqualTo(200.0);
    }

    @Test
    void 缓冲填满后只统计最近窗口() {
        // 填满 13 次采样（窗口 60 秒），期间每次 +100 条
        for (int i = 0; i < ThroughputSampler.SAMPLES; i++) {
            ingest(100);
            tick(5_000);
        }
        assertThat(sampler.snapshot().ingestTps()).isEqualTo(20.0);
        // 此后完全没有流量，窗口滑过 60 秒后速率应回落到 0
        for (int i = 0; i < ThroughputSampler.SAMPLES; i++) {
            tick(5_000);
        }
        assertThat(sampler.snapshot().ingestTps()).isEqualTo(0.0);
        assertThat(sampler.snapshot().ingestTotal()).isEqualTo(100L * ThroughputSampler.SAMPLES);
    }

    @Test
    void 死信按所有原因合计() {
        meters.counter("conduit.pipeline.dead", "reason", "PROCESSING_ERROR").increment(3);
        meters.counter("conduit.pipeline.dead", "reason", "TENANT_DISABLED").increment(2);
        sampler.sample();
        assertThat(sampler.snapshot().deadTotal()).isEqualTo(5);
    }

    /** 驱动一个采样器走完「基线 + 500 条 + 5 秒」的固定剧本。 */
    private static ThroughputView drive(ThroughputSampler sampler, MeterRegistry m, AtomicLong clock) {
        sampler.sample();
        m.counter("conduit.pipeline.processed", "type", "property").increment(500);
        clock.addAndGet(5_000);
        sampler.sample();
        return sampler.snapshot();
    }

    @Test
    void fallsBackToLocalViewWhenRedisFails() {
        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        when(broken.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("redis down"));

        ThroughputView expected = drive(sampler, meters, now);

        MeterRegistry m2 = new SimpleMeterRegistry();
        AtomicLong clock2 = new AtomicLong(1_000_000L);
        ThroughputSampler withRedis = new ThroughputSampler(m2, clock2::get, broken, "i-1");
        ThroughputView actual = drive(withRedis, m2, clock2);

        assertThat(actual).isEqualTo(expected);
        assertThat(actual.ingestTps()).isEqualTo(100.0);
    }

    @Test
    void fallsBackWhenRedisTimesOutMidway() {
        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        when(broken.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new QueryTimeoutException("timeout"));
        MeterRegistry m2 = new SimpleMeterRegistry();
        AtomicLong clock2 = new AtomicLong(1_000_000L);
        ThroughputSampler withRedis = new ThroughputSampler(m2, clock2::get, broken, "i-1");
        assertThat(drive(withRedis, m2, clock2).ingestTotal()).isEqualTo(500);
    }

    @Test
    void fallsBackOnAnyRuntimeExceptionAndOnMalformedReply() {
        // 非 Redis 异常（如脚本返回类型异常）同样退回本进程口径，不能让采样线程中断
        StringRedisTemplate odd = mock(StringRedisTemplate.class);
        when(odd.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new IllegalArgumentException("odd"));
        MeterRegistry m2 = new SimpleMeterRegistry();
        AtomicLong clock2 = new AtomicLong(1_000_000L);
        ThroughputSampler s = new ThroughputSampler(m2, clock2::get, odd, "i-1");
        assertThat(drive(s, m2, clock2).ingestTps()).isEqualTo(100.0);

        StringRedisTemplate shortReply = mock(StringRedisTemplate.class);
        when(shortReply.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of("1.0"));
        MeterRegistry m3 = new SimpleMeterRegistry();
        AtomicLong clock3 = new AtomicLong(1_000_000L);
        ThroughputSampler s3 = new ThroughputSampler(m3, clock3::get, shortReply, "i-1");
        assertThat(drive(s3, m3, clock3).ingestTotal()).isEqualTo(500);
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishesAndAggregatesInOneScriptCallWithoutScan() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of("80.0", "400", "2", "120.0"));
        MeterRegistry m2 = new SimpleMeterRegistry();
        AtomicLong clock2 = new AtomicLong(1_000_000L);
        ThroughputSampler s = new ThroughputSampler(m2, clock2::get, redis, "i-1");

        ThroughputView v = drive(s, m2, clock2);

        assertThat(v.ingestTps()).isEqualTo(80.0);
        assertThat(v.peakTps()).isEqualTo(120.0);
        assertThat(v.ingestTotal()).isEqualTo(400);
        assertThat(v.deadTotal()).isEqualTo(2);
        // 每次采样恰好一次脚本往返（发布 + 汇总 + 峰值原子完成），从不扫描键空间
        verify(redis, times(2)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        verify(redis, never()).scan(any());
        verify(redis, never()).keys(any());
    }

    @Test
    void clusterTpsUnknownStaysNull() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of("", "0", "0", ""));
        MeterRegistry m2 = new SimpleMeterRegistry();
        ThroughputSampler s = new ThroughputSampler(m2, now::get, redis, "i-1");
        s.sample();
        assertThat(s.snapshot().ingestTps()).isNull();
        assertThat(s.snapshot().peakTps()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void stopRemovesOwnEntryAndToleratesRedisFailure() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hash = mock(HashOperations.class);
        when(redis.<Object, Object>opsForHash()).thenReturn(hash);
        ThroughputSampler s = new ThroughputSampler(meters, now::get, redis, "i-1");
        s.stop();
        verify(hash).delete(ThroughputSampler.INSTANCES_KEY, "i-1");

        when(hash.delete(anyString(), any())).thenThrow(new RedisConnectionFailureException("down"));
        s.stop(); // 不抛出
    }

    @Test
    void singleInstanceEqualsLocalView() {
        // 没有 Redis 的采样器就是纯本进程口径：快照与手工推算的数一致
        ThroughputView v = drive(sampler, meters, now);
        assertThat(v.ingestTps()).isEqualTo(100.0);
        assertThat(v.peakTps()).isEqualTo(100.0);
        assertThat(v.ingestTotal()).isEqualTo(500);
        assertThat(v.deadTotal()).isZero();
        assertThat(v.windowSeconds()).isEqualTo(60);
    }
}
