package dev.conduit.server.batch;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * {@link BatchRateLimiter}：每秒补充 rate 个令牌、突发不超过 rate；同租户多任务超过租户上限时按比例分配；不同租户互不影响。
 */
class BatchRateLimiterTest {

    @Test
    void refillsRatePerSecondAndBurstNeverExceedsRate() {
        BatchRateLimiter limiter = new BatchRateLimiter(50);
        limiter.allocate(List.of(new BatchRateLimiter.Demand(1, 100, 10)), 0);

        // 新桶为满桶：一次最多 10 个
        assertThat(limiter.acquire(1, 100, 0)).isEqualTo(10);
        assertThat(limiter.acquire(1, 100, 0)).isZero();
        // 半秒补 5 个
        assertThat(limiter.acquire(1, 100, 500)).isEqualTo(5);
        // 空闲很久也只攒满 10 个
        assertThat(limiter.acquire(1, 100, 60_000)).isEqualTo(10);
        // 只取想要的数量，余下的留着
        assertThat(limiter.acquire(1, 3, 61_000)).isEqualTo(3);
        assertThat(limiter.acquire(1, 100, 61_000)).isEqualTo(7);
    }

    @Test
    void refundReturnsUnusedTokensUpToCapacity() {
        BatchRateLimiter limiter = new BatchRateLimiter(50);
        limiter.allocate(List.of(new BatchRateLimiter.Demand(1, 100, 10)), 0);
        assertThat(limiter.acquire(1, 10, 0)).isEqualTo(10);
        limiter.refund(1, 4);
        assertThat(limiter.acquire(1, 100, 0)).isEqualTo(4);
        limiter.refund(1, 1000);
        assertThat(limiter.acquire(1, 100, 0)).isEqualTo(10);
    }

    @Test
    void sameTenantJobsShareTheTenantCapProportionally() {
        BatchRateLimiter limiter = new BatchRateLimiter(50);
        limiter.allocate(List.of(new BatchRateLimiter.Demand(1, 100, 10), new BatchRateLimiter.Demand(2, 100, 50),
                new BatchRateLimiter.Demand(3, 200, 50)), 0);

        assertThat(limiter.rateOf(1)).isCloseTo(50.0 * 10 / 60, within(1e-9));
        assertThat(limiter.rateOf(2)).isCloseTo(50.0 * 50 / 60, within(1e-9));
        // 另一个租户不受影响
        assertThat(limiter.rateOf(3)).isEqualTo(50.0);

        // 起始满桶 + 10 秒补充：每秒约 8 与 41～42 台（桶容量即速率，小数余量不跨秒累积），合计不超过租户上限的 11 秒量
        int a = limiter.acquire(1, 1000, 0);
        int b = limiter.acquire(2, 1000, 0);
        for (long t = 1000; t <= 10_000; t += 1000) {
            a += limiter.acquire(1, 1000, t);
            b += limiter.acquire(2, 1000, t);
        }
        assertThat(a).isBetween(85, 92);
        assertThat(b).isBetween(445, 459);
        assertThat(a + b).isLessThanOrEqualTo(50 * 11);
    }

    @Test
    void reallocationDropsReleasedJobsAndRestoresFullRate() {
        BatchRateLimiter limiter = new BatchRateLimiter(50);
        limiter.allocate(List.of(new BatchRateLimiter.Demand(1, 100, 10), new BatchRateLimiter.Demand(2, 100, 50)), 0);
        limiter.allocate(List.of(new BatchRateLimiter.Demand(1, 100, 10)), 1000);
        assertThat(limiter.rateOf(2)).isZero();
        assertThat(limiter.acquire(2, 5, 1000)).isZero();
        assertThat(limiter.rateOf(1)).isEqualTo(10.0);
    }

    @Test
    void fractionalShareStillAdvancesOneDeviceAtATime() {
        BatchRateLimiter limiter = new BatchRateLimiter(1);
        limiter.allocate(List.of(new BatchRateLimiter.Demand(1, 100, 1), new BatchRateLimiter.Demand(2, 100, 1)), 0);
        assertThat(limiter.rateOf(1)).isEqualTo(0.5);
        int got = 0;
        for (long t = 0; t <= 10_000; t += 500) {
            got += limiter.acquire(1, 10, t);
        }
        assertThat(got).isBetween(5, 7);
    }

    @Test
    void effectiveRateIsTheJobRateUnderTheCap() {
        assertThat(BatchRateLimiter.effectiveRate(10, 40, 50)).isEqualTo(10.0);
        assertThat(BatchRateLimiter.effectiveRate(10, 60, 50)).isCloseTo(8.333, within(0.001));
        assertThat(BatchRateLimiter.effectiveRate(0, 60, 50)).isZero();
    }
}
