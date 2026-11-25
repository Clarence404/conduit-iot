package dev.conduit.server.command;

import dev.conduit.server.tenant.system.CommandSweepMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 超时清扫：两条规则的到期边界、宽限期、每天一次的保留期清理，失败（含 Error）不终止定时任务，start 幂等。 */
class CommandSweeperTest {

    private static final Instant T0 = Instant.parse("2026-11-25T08:00:00Z");

    CommandSweepMapper mapper = mock(CommandSweepMapper.class);
    Clock clock = mock(Clock.class);
    CommandProperties props = new CommandProperties(5, Duration.ofSeconds(30), Duration.ofDays(90),
            Duration.ofSeconds(2));
    CommandSweeper sweeper;

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenReturn(T0);
        sweeper = new CommandSweeper(mapper, props, clock);
    }

    private static OffsetDateTime odt(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }

    @Test
    void sweepsSentAtExpiryAndPendingAfterGrace() {
        when(mapper.timeOut(eq("SENT"), any(), any(), any())).thenReturn(2);
        when(mapper.timeOut(eq("PENDING"), any(), any(), any())).thenReturn(1);

        CommandSweeper.Result r = sweeper.runOnce();

        verify(mapper).timeOut("SENT", null, odt(T0), odt(T0));
        verify(mapper).timeOut("PENDING", "NO_DISPATCH_REPORT", odt(T0.minusSeconds(30)), odt(T0));
        assertThat(r.timedOut()).isEqualTo(3);
    }

    @Test
    void purgesOncePerDay() {
        when(mapper.purgeCreatedBefore(any())).thenReturn(4);

        assertThat(sweeper.runOnce().purged()).isEqualTo(4);
        verify(mapper).purgeCreatedBefore(odt(T0.minus(Duration.ofDays(90))));

        when(clock.instant()).thenReturn(T0.plus(Duration.ofHours(23)));
        assertThat(sweeper.runOnce().purged()).isZero();
        verify(mapper, times(1)).purgeCreatedBefore(any());

        Instant nextDay = T0.plus(Duration.ofHours(24));
        when(clock.instant()).thenReturn(nextDay);
        sweeper.runOnce();
        verify(mapper).purgeCreatedBefore(odt(nextDay.minus(Duration.ofDays(90))));
    }

    @Test
    void purgeNowIgnoresTheDailySchedule() {
        sweeper.runOnce();
        sweeper.purgeExpired();
        verify(mapper, times(2)).purgeCreatedBefore(odt(T0.minus(Duration.ofDays(90))));
    }

    @Test
    void failedPurgeIsRetriedOnTheNextRun() {
        when(mapper.purgeCreatedBefore(any()))
                .thenThrow(new DataAccessResourceFailureException("down"))
                .thenReturn(1);

        sweeper.runQuietly();
        assertThat(sweeper.runOnce().purged()).isEqualTo(1);
    }

    @Test
    void failureIsSwallowedByTheScheduledEntry() {
        when(mapper.timeOut(anyString(), isNull(), any(), any())).thenThrow(new DataAccessResourceFailureException("down"));

        sweeper.runQuietly();

        verify(mapper, never()).purgeCreatedBefore(any());
    }

    @Test
    void errorIsSwallowedByTheScheduledEntry() {
        when(mapper.timeOut(anyString(), any(), any(), any())).thenThrow(new StackOverflowError("boom"));

        sweeper.runQuietly();

        verify(mapper, never()).purgeCreatedBefore(any());
    }

    @Test
    void scheduleKeepsRunningAfterAnError() {
        CommandSweeper fast = new CommandSweeper(mapper,
                new CommandProperties(5, Duration.ofSeconds(30), Duration.ofDays(90), Duration.ofMillis(10)), clock);
        when(mapper.timeOut(anyString(), any(), any(), any()))
                .thenThrow(new AssertionError("boom"))
                .thenReturn(0);
        fast.start();
        try {
            // 第一轮抛 Error；若没被捕获，ScheduledExecutorService 会静默取消后续执行
            verify(mapper, timeout(3000).atLeast(4)).timeOut(anyString(), any(), any(), any());
        } finally {
            fast.stop();
        }
    }

    @Test
    void startIsIdempotent() {
        try {
            sweeper.start();
            ScheduledExecutorService first = sweeper.executor();
            sweeper.start();
            assertThat(sweeper.executor()).isSameAs(first);

            sweeper.stop();
            sweeper.start();
            assertThat(sweeper.executor()).isNotSameAs(first);
            assertThat(first.isShutdown()).isTrue();
        } finally {
            sweeper.stop();
        }
    }
}
