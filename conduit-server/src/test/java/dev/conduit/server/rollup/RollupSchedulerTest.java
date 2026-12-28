package dev.conduit.server.rollup;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 小时汇总的调度：某一天算不出来时，其他日子照常算；时序库整个不可用时不逐天空试。 */
@SuppressWarnings("unchecked")
class RollupSchedulerTest {

    static final UncheckedIOException BROKEN = new UncheckedIOException(new IOException("broken"));

    final Clock clock = Clock.fixed(Instant.parse("2026-12-28T04:00:00Z"), ZoneOffset.UTC);
    final long today = RollupTime.dayOf(clock.millis());
    final Map<Long, Long> done = new HashMap<>();
    final RollupStore store = mock(RollupStore.class);
    final RollupWorker worker = mock(RollupWorker.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    RollupScheduler scheduler;

    @BeforeEach
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(store.doneDays()).thenReturn(done);
        when(store.oldestDay()).thenReturn(today - 4);
        when(worker.day(anyLong(), any())).thenAnswer(i -> {
            done.put(i.getArgument(0), 1L);
            return true;
        });
        scheduler = new RollupScheduler(store, worker, mock(LateData.class), RollupIT.PROPS, redis, clock, meters);
    }

    private double pending() {
        return meters.get("conduit.rollup.pending.days").gauge().value();
    }

    @Test
    void oneBadDayDoesNotBlockTheOthers() {
        doThrow(BROKEN).when(worker).day(eq(today - 2), any());

        scheduler.round();

        assertThat(done).containsOnlyKeys(today - 1, today - 3, today - 4);
        assertThat(pending()).isEqualTo(1);

        // 又缺一天时，上次失败的排在后面
        done.remove(today - 4);
        scheduler.round();
        InOrder order = inOrder(worker);
        order.verify(worker).day(eq(today - 3), any());
        order.verify(worker, times(2)).day(eq(today - 4), any());
        order.verify(worker).day(eq(today - 2), any());
    }

    @Test
    void stopsTheRoundWhenTheDatabaseIsDown() {
        doThrow(BROKEN).when(worker).day(anyLong(), any());

        assertThatThrownBy(scheduler::round).isSameAs(BROKEN);

        verify(worker).day(eq(today - 2), any());
        verify(worker, never()).day(eq(today - 3), any());
        assertThat(pending()).isEqualTo(4);
    }
}
