package dev.conduit.server.replay;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.Delivery;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.pipeline.Backoff;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import dev.conduit.server.pipeline.IngestSource;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.telemetry.TelemetryPoint;
import dev.conduit.server.telemetry.TelemetryUnavailableException;
import dev.conduit.server.telemetry.WriteResult;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ReplayService 单元测试：提交 / 查询 / 取消对 {@link ReplayJobStore} 打桩（参数校验、同时只允许一个任务的 409、
 * 取消 409、快照映射）；批处理部分（id 区间、四项计数、可恢复错误重试、不写死信不 ACK、序号进位）直接调用批处理方法。
 * 执行循环（取消、失败、断点续跑）的单元测试见 {@link ReplayRunnerTest}。
 */
class ReplayServiceTest {

    static final long FROM = 1760400000000L;
    static final long TO = FROM + 1000;
    static final long NOW = 1760400009999L;

    MessageBus bus = mock(MessageBus.class);
    TelemetryIngestor ingestor = mock(TelemetryIngestor.class);
    ReplayJobStore store = mock(ReplayJobStore.class);
    Clock clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
    Backoff backoff = new Backoff(Duration.ofMillis(1), Duration.ofMillis(2), 3);
    ReplayService service = new ReplayService(store, bus, ingestor, clock, backoff);

    @BeforeEach
    void setUp() {
        when(ingestor.write(anyList())).thenReturn(WriteResult.ok());
        when(bus.range(anyString(), anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(store.latest()).thenReturn(Optional.empty());
    }

    /** 一条 RUNNING 任务记录，提交时刻为 NOW。 */
    static ReplayJob runningJob() {
        ReplayJob job = new ReplayJob();
        job.setId(7L);
        job.setFromMs(FROM);
        job.setToMs(TO);
        job.setState(ReplayState.RUNNING);
        job.setCancelRequested(false);
        job.setScanned(0L);
        job.setWritten(0L);
        job.setSkipped(0L);
        job.setRejected(0L);
        job.setStartedAt(OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));
        return job;
    }

    /** 一条属性上报消息（payload 无关紧要，解码由被 mock 的 ingestor 决定）。 */
    static Delivery property(String id, String deviceKey) {
        RawMessage m = new RawMessage("pk", deviceKey, MessageType.PROPERTY,
                "{}".getBytes(StandardCharsets.UTF_8), FROM, Map.of());
        return new Delivery("test:up", id, RawMessageCodec.toFields(m), 0);
    }

    /** 一条上下线事件消息：重放只处理属性消息，这类消息应计入 skipped。 */
    private static Delivery presence(String id, String deviceKey) {
        RawMessage m = new RawMessage("pk", deviceKey, MessageType.PRESENCE_CONNECTED,
                new byte[0], FROM, Map.of());
        return new Delivery("test:up", id, RawMessageCodec.toFields(m), 0);
    }

    /** 信封字段不全（缺 productKey 等）无法还原成 RawMessage 的损坏条目：重放应计入 skipped 而不是中止。 */
    private static Delivery broken(String id) {
        return new Delivery("test:up", id, Map.of("dk", "d1"), 0);
    }

    /** 一个已通过校验的数据点，供 prepare 的 mock 返回。 */
    static TelemetryPoint point(String deviceKey) {
        return new TelemetryPoint(1L, "pk", deviceKey, FROM, Map.of("Ua", 220.5));
    }

    /** 让 ingestor.prepare 对任意消息都成功，返回指定设备的数据点且没有被剔除的字段。 */
    private void prepares(String deviceKey) {
        when(ingestor.prepare(anyString(), any(), any())).thenReturn(
                new TelemetryIngestor.Prepared(point(deviceKey), List.of()));
    }

    // ---- 提交、查询、取消 ----

    @Test
    void statusIsNoneBeforeAnyTask() {
        assertThat(service.status()).isEqualTo(ReplayStatus.none());
    }

    @Test
    void startReturnsTheSnapshotTakenAtSubmission() {
        when(store.insertRunning(FROM, TO, "sysadmin", Instant.ofEpochMilli(NOW))).thenReturn(Optional.of(runningJob()));

        ReplayStatus status = service.start(new ReplayRequest(FROM, TO), "sysadmin");

        assertThat(status.state()).isEqualTo(ReplayState.RUNNING);
        assertThat(status.from()).isEqualTo(FROM);
        assertThat(status.to()).isEqualTo(TO);
        assertThat(status.startedAt()).isEqualTo(NOW);
        assertThat(status.finishedAt()).isNull();
        assertThat(status.scanned()).isZero();
        assertThat(status.error()).isNull();
    }

    @Test
    void invalidRequestIsRejectedBeforeTouchingTheStore() {
        assertThatThrownBy(() -> service.start(new ReplayRequest(TO, FROM), "sysadmin"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(store, never()).insertRunning(anyLong(), anyLong(), any(), any());
    }

    @Test
    void refusesASecondTaskWhileOneIsRunning() {
        when(store.insertRunning(anyLong(), anyLong(), any(), any())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.start(new ReplayRequest(FROM, TO), "sysadmin"))
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("REPLAY_ALREADY_RUNNING"))
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void cancellingWithoutARunningTaskIsAConflict() {
        when(store.requestCancel()).thenReturn(false);

        assertThatThrownBy(() -> service.cancel())
                .isInstanceOf(ApiException.class)
                .satisfies(e -> assertThat(((ApiException) e).code()).isEqualTo("REPLAY_NOT_RUNNING"))
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void cancellingReturnsTheCurrentSnapshotWhichIsStillRunning() {
        ReplayJob job = runningJob();
        job.setCancelRequested(true);
        when(store.requestCancel()).thenReturn(true);
        when(store.latest()).thenReturn(Optional.of(job));

        ReplayStatus status = service.cancel();

        assertThat(status.state()).isEqualTo(ReplayState.RUNNING);
        verify(store).requestCancel();
    }

    @Test
    void statusOfAFinishedJobCarriesTheEndTimeCountsAndError() {
        ReplayJob job = runningJob();
        job.setState(ReplayState.FAILED);
        job.setScanned(4L);
        job.setWritten(1L);
        job.setSkipped(2L);
        job.setRejected(1L);
        job.setError("influx down");
        job.setFinishedAt(OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW + 5), ZoneOffset.UTC));
        when(store.latest()).thenReturn(Optional.of(job));

        assertThat(service.status()).isEqualTo(new ReplayStatus(ReplayState.FAILED, FROM, TO, NOW, NOW + 5,
                4L, 1L, 2L, 1L, "influx down", null));
    }

    @Test
    void aRunningJobNeverShowsAnEndTimeOrError() {
        ReplayJob job = runningJob();
        job.setError("stale");
        job.setFinishedAt(OffsetDateTime.ofInstant(Instant.ofEpochMilli(NOW + 5), ZoneOffset.UTC));
        when(store.latest()).thenReturn(Optional.of(job));

        assertThat(service.status().finishedAt()).isNull();
        assertThat(service.status().error()).isNull();
    }

    // ---- 批处理 ----

    @Test
    void readsTheHalfOpenRangeAsAnInclusiveIdRange() {
        assertThat(ReplayService.startId(FROM)).isEqualTo("1760400000000-0");
        assertThat(ReplayService.endId(TO)).isEqualTo("1760400000999-18446744073709551615");

        service.readBatch(BusLayout.LEGACY_KEY, ReplayService.startId(FROM), ReplayService.endId(TO));

        // 总线尚无可读流（mock）时退回旧单流键
        verify(bus).range(BusLayout.LEGACY_KEY, "1760400000000-0", "1760400000999-18446744073709551615", 500);
    }

    @Test
    void preparesEveryMessageWithTheReplaySource() {
        prepares("d1");

        service.replayBatch(List.of(property("1760400000000-0", "d1")));

        verify(ingestor).prepare(anyString(), any(), eq(IngestSource.REPLAY));
    }

    @Test
    void countsWrittenSkippedAndRejected() {
        when(ingestor.prepare(anyString(), any(), any()))
                .thenReturn(new TelemetryIngestor.Prepared(point("d1"), List.of()))
                .thenThrow(new DecodeException(DeadReason.FIELD_REJECTED, "all fields rejected"));

        ReplayService.BatchCounts counts = service.replayBatch(List.of(
                property("1760400000000-0", "d1"),
                presence("1760400000001-0", "d1"),
                broken("1760400000002-0"),
                property("1760400000003-0", "d2")));

        assertThat(counts).isEqualTo(new ReplayService.BatchCounts(1, 2, 1));
    }

    @Test
    void countsADecodeFailureThatIsNotAFieldRejectionAsSkipped() {
        when(ingestor.prepare(anyString(), any(), any()))
                .thenThrow(new DecodeException(DeadReason.UNKNOWN_DEVICE, "ghost"));

        ReplayService.BatchCounts counts = service.replayBatch(List.of(property("1760400000000-0", "ghost")));

        assertThat(counts).isEqualTo(new ReplayService.BatchCounts(0, 1, 0));
    }

    @Test
    void countsPointsThatInfluxRejectsAsSkipped() {
        prepares("d1");
        when(ingestor.write(anyList()))
                .thenReturn(new WriteResult(List.of(new WriteResult.Rejected(1, "type conflict"))));

        ReplayService.BatchCounts counts = service.replayBatch(
                List.of(property("1760400000000-0", "d1"), property("1760400000001-0", "d1")));

        assertThat(counts).isEqualTo(new ReplayService.BatchCounts(1, 1, 0));
    }

    @Test
    void neverWritesDeadLettersAndNeverAcks() {
        when(ingestor.prepare(anyString(), any(), any()))
                .thenThrow(new DecodeException(DeadReason.FIELD_REJECTED, "all fields rejected"));

        service.replayBatch(List.of(property("1760400000000-0", "ghost")));

        verify(bus, never()).recordDead(any(), anyString(), any());
        verify(bus, never()).deadLetter(anyString(), any(), anyString());
        verify(bus, never()).ack(anyString(), anyList());
    }

    @Test
    void retriesARecoverableFailureFromTheStreamRead() {
        when(bus.range(anyString(), anyString(), anyString(), anyInt()))
                .thenThrow(new TelemetryUnavailableException(new RuntimeException("redis blip")))
                .thenReturn(List.of(property("1760400000000-0", "d1")));

        assertThat(service.readBatch(BusLayout.LEGACY_KEY, "1760400000000-0", ReplayService.endId(TO))).hasSize(1);
    }

    @Test
    void failsWithTheLastErrorWhenTheWriteKeepsFailing() {
        prepares("d1");
        when(ingestor.write(anyList()))
                .thenThrow(new TelemetryUnavailableException(new RuntimeException("influx down")));

        assertThatThrownBy(() -> service.replayBatch(List.of(property("1760400000000-0", "d1"))))
                .hasMessageContaining("influx down");
    }

    @Test
    void continuesAfterTheLastEntryOfEachBatch() {
        assertThat(ReplayService.nextId("1760400000000-7")).isEqualTo("1760400000000-8");
    }

    @Test
    void movesToTheNextMillisecondWhenTheSequenceIsTheUnsignedMaximum() {
        assertThat(ReplayService.nextId("1760400000000-18446744073709551615")).isEqualTo("1760400000001-0");
        assertThat(ReplayService.nextId("1760400000000-9223372036854775807"))
                .isEqualTo("1760400000000-9223372036854775808");
    }
}
