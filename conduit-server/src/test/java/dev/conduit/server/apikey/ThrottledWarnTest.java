package dev.conduit.server.apikey;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** 按键限频的 WARN 闸门：同一键 60 秒内只放行一次，不同键互不影响。 */
class ThrottledWarnTest {

    private final AtomicLong now = new AtomicLong(1_000_000);

    private final Clock clock = new Clock() {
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
            return Instant.ofEpochMilli(now.get());
        }
    };

    @Test
    void oncePerMinutePerKey() {
        ThrottledWarn warn = new ThrottledWarn(clock);
        assertThat(warn.tryAcquire("a")).isTrue();
        assertThat(warn.tryAcquire("a")).isFalse();
        assertThat(warn.tryAcquire("b")).isTrue();
        now.addAndGet(59_999);
        assertThat(warn.tryAcquire("a")).isFalse();
        now.addAndGet(1);
        assertThat(warn.tryAcquire("a")).isTrue();
        assertThat(warn.tryAcquire("a")).isFalse();
    }
}
