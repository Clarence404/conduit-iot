package dev.conduit.server.rules.runtime;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link RuleRuntimeProperties} 的启动校验：数值为正，且 heartbeat &lt; member-ttl &lt; lease。 */
class RuleRuntimePropertiesTest {

    private static RuleRuntimeProperties of(Duration poll, Duration heartbeat, Duration ttl, Duration lease,
                                            int batch, Duration ckInterval, int ckMessages) {
        return new RuleRuntimeProperties(true, poll, heartbeat, ttl, lease, batch, ckInterval, ckMessages);
    }

    private static RuleRuntimeProperties withTimes(Duration heartbeat, Duration ttl, Duration lease) {
        return of(Duration.ofSeconds(2), heartbeat, ttl, lease, 2000, Duration.ofSeconds(5), 50000);
    }

    @Test
    void specDefaultsAreValid() {
        RuleRuntimeProperties p = withTimes(Duration.ofSeconds(5), Duration.ofSeconds(15), Duration.ofSeconds(30));
        assertThat(p.batch()).isEqualTo(2000);
        assertThat(p.checkpointMessages()).isEqualTo(50000);
    }

    @Test
    void heartbeatMustBeLessThanMemberTtl() {
        assertThatThrownBy(() -> withTimes(Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("heartbeat");
    }

    @Test
    void memberTtlMustBeLessThanLease() {
        assertThatThrownBy(() -> withTimes(Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("member-ttl");
    }

    @Test
    void nonPositiveValuesFail() {
        Duration ok = Duration.ofSeconds(5);
        assertThatThrownBy(() -> of(Duration.ZERO, ok, Duration.ofSeconds(15), Duration.ofSeconds(30), 1, ok, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> of(ok, Duration.ofSeconds(-1), Duration.ofSeconds(15), Duration.ofSeconds(30), 1, ok, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> of(ok, ok, Duration.ofSeconds(15), Duration.ofSeconds(30), 0, ok, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> of(ok, ok, Duration.ofSeconds(15), Duration.ofSeconds(30), 1, Duration.ZERO, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> of(ok, ok, Duration.ofSeconds(15), Duration.ofSeconds(30), 1, ok, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
