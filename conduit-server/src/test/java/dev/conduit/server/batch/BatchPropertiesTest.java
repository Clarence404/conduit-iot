package dev.conduit.server.batch;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 批量任务配置的启动校验：stale-claim 必须长于租约、跟踪任务上限为正。 */
class BatchPropertiesTest {

    private static BatchProperties with(Duration lease, Duration heartbeat, Duration staleClaim, int maxTracking) {
        BatchProperties d = BatchProperties.defaults();
        return new BatchProperties(d.maxTargets(), d.maxActivePerTenant(), d.executor(), d.poll(), d.claimPerRound(),
                d.maxJobsPerInstance(), maxTracking, lease, heartbeat, d.tick(), d.resultBatch(), d.retryOffline(),
                staleClaim, d.maxRatePerTenant(), d.trackingGrace(), d.retention());
    }

    @Test
    void defaultsAreValid() {
        BatchProperties d = BatchProperties.defaults();
        assertThat(d.staleClaim()).isGreaterThan(d.lease());
        assertThat(d.maxTrackingJobsPerInstance()).isEqualTo(500);
    }

    @Test
    void staleClaimMustBeLongerThanLease() {
        assertThatThrownBy(() -> with(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(30), 500))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("stale-claim");
        assertThatThrownBy(() -> with(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(10), 500))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("stale-claim");
        assertThat(with(Duration.ofSeconds(4), Duration.ofSeconds(1), Duration.ofSeconds(5), 500).staleClaim())
                .isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void trackingCapMustBePositive() {
        assertThatThrownBy(() -> with(Duration.ofSeconds(30), Duration.ofSeconds(10), Duration.ofSeconds(60), 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("max-tracking-jobs-per-instance");
    }
}
