package dev.conduit.transport.http;

import dev.conduit.transport.http.DeviceAuthenticator.Status;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** 设备认证的缓存、沿用与限流（V1.1-A）：假的校验器与可拨动的时钟。 */
class DeviceAuthenticatorTest {

    private static final HttpUplinkProperties PROPS = new HttpUplinkProperties(true, "http://x", "t", 8, 3,
            Duration.ofSeconds(1), Duration.ofMinutes(1), Duration.ofMinutes(10));

    private long now = 1_800_000_000_000L;
    private int calls;
    private boolean serverDown;
    private String secret = "s1";

    private final DeviceAuthenticator auth = new DeviceAuthenticator((key, given) -> {
        calls++;
        if (serverDown) {
            throw new IllegalStateException("down");
        }
        return "dev-1".equals(key) && secret.equals(given) ? Optional.of("pk1") : Optional.empty();
    }, PROPS, new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now);
        }
    });

    private Status status(String key, String given) {
        return auth.authenticate(key, given).status();
    }

    @Test
    void asksTheServerOncePerMinute() {
        assertThat(auth.authenticate("dev-1", "s1")).isEqualTo(new DeviceAuthenticator.Result(Status.OK, "pk1"));
        now += 59_000;
        assertThat(status("dev-1", "s1")).isEqualTo(Status.OK);
        assertThat(calls).isEqualTo(1);
        now += 2_000;
        assertThat(status("dev-1", "s1")).isEqualTo(Status.OK);
        assertThat(calls).isEqualTo(2);
    }

    /** server 停机时，之前通过的沿用到 10 分钟；没见过的设备与换了密钥的不能放行，也不能说成密钥错。 */
    @Test
    void reusesRecentResultsWhileTheServerIsDown() {
        status("dev-1", "s1");
        serverDown = true;
        now += 9 * 60_000;
        assertThat(status("dev-1", "s1")).isEqualTo(Status.OK);
        assertThat(status("dev-1", "other")).isEqualTo(Status.UNAVAILABLE);
        assertThat(status("dev-2", "s1")).isEqualTo(Status.UNAVAILABLE);
        now += 60_000;
        assertThat(status("dev-1", "s1")).isEqualTo(Status.UNAVAILABLE);
    }

    /** 重置密钥：旧密钥最多还能用 1 分钟，新密钥立即可用。 */
    @Test
    void resetSecretTakesEffectWithinAMinute() {
        status("dev-1", "s1");
        secret = "s2";
        assertThat(status("dev-1", "s1")).isEqualTo(Status.OK);
        now += 61_000;
        assertThat(status("dev-1", "s1")).isEqualTo(Status.DENIED);
        assertThat(status("dev-1", "s2")).isEqualTo(Status.OK);
    }

    /** 拿错误密钥狂试的人，不能让设备自己的结果失效，也不能占掉它的额度。 */
    @Test
    void wrongSecretsDoNotAffectTheRealDevice() {
        status("dev-1", "s1");
        for (int i = 0; i < 20; i++) {
            assertThat(status("dev-1", "bad")).isEqualTo(Status.DENIED);
        }
        int before = calls;
        assertThat(status("dev-1", "s1")).isEqualTo(Status.OK);
        assertThat(calls).isEqualTo(before);
    }

    @Test
    void remembersDenialsBriefly() {
        assertThat(status("dev-2", "s1")).isEqualTo(Status.DENIED);
        assertThat(status("dev-2", "s1")).isEqualTo(Status.DENIED);
        assertThat(calls).isEqualTo(1);
        now += DeviceAuthenticator.DENY_MILLIS;
        status("dev-2", "s1");
        assertThat(calls).isEqualTo(2);
    }

    @Test
    void limitsRequestsPerSecond() {
        status("dev-1", "s1");
        for (int i = 0; i < 3; i++) {
            assertThat(status("dev-1", "s1")).isEqualTo(Status.OK);
        }
        assertThat(status("dev-1", "s1")).isEqualTo(Status.RATE_LIMITED);
        now += 1000;
        assertThat(status("dev-1", "s1")).isEqualTo(Status.OK);
    }

    @Test
    void refusesInvalidKeysWithoutAsking() {
        assertThat(status("conduit-transport", "x")).isEqualTo(Status.DENIED);
        assertThat(status("a b", "x")).isEqualTo(Status.DENIED);
        assertThat(status("dev-1", "")).isEqualTo(Status.DENIED);
        assertThat(calls).isZero();
    }
}
