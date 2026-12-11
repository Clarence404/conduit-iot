package dev.conduit.server.replay;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.server.pipeline.Backoff;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.telemetry.TelemetryUnavailableException;
import dev.conduit.server.telemetry.WriteResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static dev.conduit.server.replay.ReplayServiceTest.FROM;
import static dev.conduit.server.replay.ReplayServiceTest.NOW;
import static dev.conduit.server.replay.ReplayServiceTest.TO;
import static dev.conduit.server.replay.ReplayServiceTest.point;
import static dev.conduit.server.replay.ReplayServiceTest.property;
import static dev.conduit.server.replay.ReplayServiceTest.runningJob;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ReplayRunner 单元测试：同步调用 {@link ReplayRunner#pollOnce()}，对 {@link ReplayJobStore} 打桩，
 * 覆盖取消、分批与断点、成功 / 失败收尾、失去租约与心跳失败时不收尾。
 */
class ReplayRunnerTest {

    private static final String OWNER = "test-owner";
    private static final String END = "1760400000999-18446744073709551615";

    MessageBus bus = mock(MessageBus.class);
    TelemetryIngestor ingestor = mock(TelemetryIngestor.class);
    ReplayJobStore store = mock(ReplayJobStore.class);
    Clock clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
    ReplayProperties props = new ReplayProperties(Duration.ofMillis(200), Duration.ofSeconds(30), Duration.ofSeconds(10));

    private ReplayRunner runner(Backoff backoff, ReplayProperties p) {
        return new ReplayRunner(store, new ReplayService(store, bus, ingestor, clock, backoff), p, clock, OWNER);
    }

    private ReplayRunner runner() {
        return runner(new Backoff(Duration.ofMillis(1), Duration.ofMillis(2), 3), props);
    }

    @BeforeEach
    void setUp() {
        when(store.claim(eq(OWNER), any(), any())).thenReturn(Optional.of(runningJob()));
        when(store.saveProgress(anyLong(), anyString(), anyMap(), anyLong(), anyLong(), anyLong(), anyLong()))
                .thenReturn(true);
        when(store.renew(anyLong(), anyString(), any(), any())).thenReturn(true);
        when(store.finish(anyLong(), anyString(), any(), any(), any())).thenReturn(true);
        when(bus.range(anyString(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(ingestor.write(anyList())).thenReturn(WriteResult.ok());
        when(ingestor.prepare(anyString(), any(), any()))
                .thenReturn(new TelemetryIngestor.Prepared(point("d1"), List.of()));
    }

    @Test
    void returnsFalseWhenThereIsNothingToClaim() {
        when(store.claim(eq(OWNER), any(), any())).thenReturn(Optional.empty());

        assertThat(runner().pollOnce()).isFalse();
        verify(bus, never()).range(anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void doesNotClaimBeforeTheBusLayoutIsReady() {
        ReplayRunner notReady = new ReplayRunner(store, new ReplayService(store, bus, ingestor, clock,
                new Backoff(Duration.ofMillis(1), Duration.ofMillis(2), 3)), props, clock, OWNER, () -> false);

        assertThat(notReady.pollOnce()).as("布局未就绪时可读流只有旧单流，认领了会什么都不重放就 SUCCEEDED").isFalse();
        verify(store, never()).claim(anyString(), any(), any());
        verify(bus, never()).range(anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void claimsWithTheConfiguredLease() {
        runner().pollOnce();

        verify(store).claim(OWNER, Instant.ofEpochMilli(NOW), Duration.ofSeconds(30));
    }

    @Test
    void aCancelRequestedBeforeTheFirstBatchEndsCancelledWithoutReading() {
        when(store.isCancelRequested(7L)).thenReturn(true);

        assertThat(runner().pollOnce()).isTrue();

        verify(store).finish(7L, OWNER, ReplayState.CANCELLED, null, Instant.ofEpochMilli(NOW));
        verify(bus, never()).range(anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void savesProgressPerBatchAndFinishesSucceeded() {
        when(bus.range(anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(property("1760400000000-6", "d1"), property("1760400000000-7", "d1")))
                .thenReturn(List.of());

        runner().pollOnce();

        verify(bus).range(BusLayout.LEGACY_KEY, "1760400000000-0", END, 500);
        verify(store).saveProgress(7L, OWNER, Map.of(BusLayout.LEGACY_KEY, "1760400000000-7"), 2, 2, 0, 0);
        verify(bus).range(BusLayout.LEGACY_KEY, "1760400000000-8", END, 500);
        verify(store).finish(7L, OWNER, ReplayState.SUCCEEDED, null, Instant.ofEpochMilli(NOW));
    }

    @Test
    void resumesAfterTheSavedCursor() {
        ReplayJob job = runningJob();
        job.setCursorId("1760400000500-3");
        when(store.claim(eq(OWNER), any(), any())).thenReturn(Optional.of(job));

        runner().pollOnce();

        verify(bus).range(BusLayout.LEGACY_KEY, "1760400000500-4", END, 500);
        verify(bus, never()).range(anyString(), eq("1760400000000-0"), anyString(), anyInt());
    }

    @Test
    void walksEveryReadableStreamPlusTheLegacyStreamAndKeepsEarlierCursors() {
        when(bus.readableKeys()).thenReturn(List.of("conduit:stream:up:2:0", "conduit:stream:up:2:1"));
        when(bus.range(eq("conduit:stream:up:2:0"), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(property("1760400000000-1", "d1"))).thenReturn(List.of());
        when(bus.range(eq("conduit:stream:up:2:1"), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(property("1760400000000-2", "d1"))).thenReturn(List.of());
        when(bus.range(eq(BusLayout.LEGACY_KEY), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(property("1760400000000-3", "d1"))).thenReturn(List.of());

        runner().pollOnce();

        verify(store).saveProgress(7L, OWNER, Map.of("conduit:stream:up:2:0", "1760400000000-1"), 1, 1, 0, 0);
        verify(store).saveProgress(7L, OWNER, Map.of("conduit:stream:up:2:0", "1760400000000-1",
                "conduit:stream:up:2:1", "1760400000000-2"), 1, 1, 0, 0);
        verify(store).saveProgress(7L, OWNER, Map.of("conduit:stream:up:2:0", "1760400000000-1",
                "conduit:stream:up:2:1", "1760400000000-2", BusLayout.LEGACY_KEY, "1760400000000-3"), 1, 1, 0, 0);
        verify(store).finish(7L, OWNER, ReplayState.SUCCEEDED, null, Instant.ofEpochMilli(NOW));
    }

    @Test
    void resumesEachStreamFromItsOwnCursorAndTreatsALegacyCursorIdAsTheLegacyStream() {
        when(bus.readableKeys()).thenReturn(List.of("conduit:stream:up:2:0", "conduit:stream:up:2:1"));
        ReplayJob job = runningJob();
        job.setCursors("{\"conduit:stream:up:2:0\":\"1760400000000-9\"}");
        when(store.claim(eq(OWNER), any(), any())).thenReturn(Optional.of(job));

        runner().pollOnce();

        verify(bus).range("conduit:stream:up:2:0", "1760400000000-10", END, 500);
        verify(bus).range("conduit:stream:up:2:1", "1760400000000-0", END, 500);

        ReplayJob legacy = runningJob();
        legacy.setCursorId("1760400000500-3");
        legacy.setCursors("{}");
        when(store.claim(eq(OWNER), any(), any())).thenReturn(Optional.of(legacy));

        runner().pollOnce();

        verify(bus).range(BusLayout.LEGACY_KEY, "1760400000500-4", END, 500);
    }

    @Test
    void stopsWithoutFinishingWhenTheLeaseIsLost() {
        when(bus.range(anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(List.of(property("1760400000000-0", "d1")));
        when(store.saveProgress(anyLong(), anyString(), anyMap(), anyLong(), anyLong(), anyLong(), anyLong()))
                .thenReturn(false);

        runner().pollOnce();

        verify(bus).range(anyString(), anyString(), anyString(), anyInt());
        verify(store, never()).finish(anyLong(), anyString(), any(), any(), any());
    }

    @Test
    void failsWithAReasonWhenTheWriteKeepsFailing() {
        when(bus.range(anyString(), anyString(), anyString(), anyInt())).thenReturn(List.of(property("1760400000000-0", "d1")));
        when(ingestor.write(anyList()))
                .thenThrow(new TelemetryUnavailableException(new RuntimeException("influx down")));

        runner().pollOnce();

        verify(store).finish(eq(7L), eq(OWNER), eq(ReplayState.FAILED),
                argThat(s -> s != null && s.contains("influx down")), eq(Instant.ofEpochMilli(NOW)));
    }

    @Test
    void anErrorFromTheIngestPathLeavesTheJobFailedNotRunning() {
        when(bus.range(anyString(), anyString(), anyString(), anyInt())).thenReturn(List.of(property("1760400000000-0", "d1")));
        when(ingestor.prepare(anyString(), any(), any())).thenThrow(new OutOfMemoryError("boom"));

        assertThatThrownBy(() -> runner().pollOnce()).isInstanceOf(OutOfMemoryError.class);

        verify(store).finish(eq(7L), eq(OWNER), eq(ReplayState.FAILED),
                argThat(s -> s != null && s.contains("boom")), any());
    }

    @Test
    void aRecoverableStoreFailureLeavesTheJobForTheNextClaimer() {
        when(bus.range(anyString(), anyString(), anyString(), anyInt())).thenReturn(List.of(property("1760400000000-0", "d1")));
        when(store.saveProgress(anyLong(), anyString(), anyMap(), anyLong(), anyLong(), anyLong(), anyLong()))
                .thenThrow(new DataAccessResourceFailureException("pg down"));

        runner().pollOnce();

        verify(store, never()).finish(anyLong(), anyString(), any(), any(), any());
    }

    @Test
    void aFailedRenewAbortsTheJobEvenInsideABackoffWithoutFinishing() {
        when(bus.range(anyString(), anyString(), anyString(), anyInt())).thenReturn(List.of(property("1760400000000-0", "d1")));
        when(ingestor.write(anyList()))
                .thenThrow(new TelemetryUnavailableException(new RuntimeException("influx down")));
        when(store.renew(anyLong(), anyString(), any(), any())).thenReturn(false);
        ReplayProperties fastHeartbeat = new ReplayProperties(Duration.ofMillis(200), Duration.ofSeconds(30),
                Duration.ofMillis(50));
        // 退避上限远长于测试：只有心跳失败中止才能让 pollOnce 及时返回。
        ReplayRunner r = runner(new Backoff(Duration.ofSeconds(5), Duration.ofSeconds(5), 1000), fastHeartbeat);

        long started = System.nanoTime();
        r.pollOnce();

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
        verify(store, atLeastOnce()).renew(7L, OWNER, Instant.ofEpochMilli(NOW), Duration.ofSeconds(30));
        verify(store, never()).finish(anyLong(), anyString(), any(), isNull(), any());
        verify(store, never()).finish(anyLong(), anyString(), any(), anyString(), any());
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void ownerIdentifiesHostProcessAndARandomSuffix() {
        String owner = ReplayRunner.defaultOwner();
        assertThat(owner).matches(".+-\\d+-[0-9a-z]{8}");
        assertThat(owner.length()).isLessThanOrEqualTo(128);
        assertThat(ReplayRunner.defaultOwner()).isNotEqualTo(owner);
        assertThat(FROM).isLessThan(TO);
    }
}
