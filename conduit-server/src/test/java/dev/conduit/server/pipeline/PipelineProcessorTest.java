package dev.conduit.server.pipeline;

import dev.conduit.common.bus.Delivery;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.command.CommandDispatch;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.command.CommandReplyParser;
import dev.conduit.server.command.CommandStatusUpdater;
import dev.conduit.server.credential.CredentialAckHandler;
import dev.conduit.server.credential.CredentialAckParser;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.gateway.DownlinkRoute;
import dev.conduit.server.ota.OtaInformHandler.InformItem;
import dev.conduit.server.ota.OtaInformHandler;
import dev.conduit.server.ota.OtaMessage;
import dev.conduit.server.ota.OtaProgressHandler;
import dev.conduit.server.pipeline.codec.DecodedPayload;
import dev.conduit.server.pipeline.codec.DecoderRegistry;
import dev.conduit.server.pipeline.codec.PayloadDecoder;
import dev.conduit.server.presence.PresenceHandler;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.shadow.ShadowMessage;
import dev.conduit.server.shadow.ShadowUplinkHandler;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.telemetry.TelemetryUnavailableException;
import dev.conduit.server.telemetry.TelemetryWriter;
import dev.conduit.server.telemetry.WriteResult;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.exceptions.PersistenceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mybatis.spring.MyBatisSystemException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PipelineProcessorTest {

    private static final String GROUP = "g";
    private static final String STREAM = "test:up";

    MessageBus bus = mock(MessageBus.class);
    DeviceIdentityLookup identities = mock(DeviceIdentityLookup.class);
    ThingModelCache thingModels = mock(ThingModelCache.class);
    DecoderRegistry decoders = mock(DecoderRegistry.class);
    PayloadDecoder decoder = mock(PayloadDecoder.class);
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    PresenceHandler presenceHandler = mock(PresenceHandler.class);
    TelemetryWriter writer = mock(TelemetryWriter.class);
    LatestValueStore latest = mock(LatestValueStore.class);
    PresenceStore presence = mock(PresenceStore.class);
    CommandStatusUpdater commands = mock(CommandStatusUpdater.class);
    ShadowUplinkHandler shadows = mock(ShadowUplinkHandler.class);
    CredentialAckHandler credentials = mock(CredentialAckHandler.class);
    OtaProgressHandler otaProgress = mock(OtaProgressHandler.class);
    OtaInformHandler otaInforms = mock(OtaInformHandler.class);
    PipelineProcessor processor;

    @BeforeEach
    void setUp() {
        PipelineProperties props = new PipelineProperties(true, GROUP, "c", 100,
                Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofSeconds(10), 5, 1);
        processor = new PipelineProcessor(bus, props, identities, thingModels, decoders, presenceHandler, writer,
                latest, presence, commands, shadows, credentials, otaProgress, otaInforms, meters, Duration.ofMillis(1), Duration.ofMillis(5));
        when(thingModels.find("pk")).thenReturn(Optional.of(new ProductProfile("standard-json", Map.of())));
        when(decoders.find("standard-json")).thenReturn(Optional.of(decoder));
        when(decoder.decode(any(), any())).thenReturn(new DecodedPayload(1L, Map.of("Ua", 1.0)));
        when(writer.write(anyList())).thenReturn(WriteResult.ok());
        // 批量查身份默认委托给逐条 find 的桩，使各用例仍可用 identities.find 描述设备
        when(identities.findAll(any())).thenAnswer(inv -> {
            Map<String, DeviceIdentity> found = new java.util.HashMap<>();
            for (String dk : inv.<java.util.Collection<String>>getArgument(0)) {
                identities.find(dk).ifPresent(i -> found.put(dk, i));
            }
            return found;
        });
    }

    private void useModel(PropertySpec... specs) {
        Map<String, PropertySpec> model = new java.util.LinkedHashMap<>();
        for (PropertySpec s : specs) {
            model.put(s.identifier(), s);
        }
        when(thingModels.find("pk")).thenReturn(Optional.of(new ProductProfile("standard-json", model)));
    }

    private static PropertySpec doubleSpec(String id) {
        return new PropertySpec(id, id, DataType.DOUBLE, null, null, null, null, Map.of());
    }

    private void decodes(Map<String, Object> values) {
        when(decoder.decode(any(), any())).thenReturn(new DecodedPayload(1L, values));
    }

    /** 整条消息进死信：先写死信记录（无 details）再 ACK。 */
    private void verifyDeadLettered(Delivery d, String reason) {
        InOrder order = inOrder(bus);
        order.verify(bus).recordDead(d, reason, Map.of());
        order.verify(bus).ack(eq(GROUP), acked(d.id()));
    }

    private double counter(String name, String reason) {
        var c = meters.find(name).tag("reason", reason).counter();
        return c == null ? 0 : c.count();
    }

    private DeviceIdentity identity(String dk) {
        return new DeviceIdentity(dk, 1L, "ENABLED", "h", "s", "pk", "ACTIVE");
    }

    private Delivery delivery(String id, String dk) {
        RawMessage m = new RawMessage("pk", dk, MessageType.PROPERTY, "{}".getBytes(StandardCharsets.UTF_8), 1L, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    private Delivery deliveryAt(String id, String dk, long receivedAt) {
        RawMessage m = new RawMessage("pk", dk, MessageType.PROPERTY, "{}".getBytes(StandardCharsets.UTF_8),
                receivedAt, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    @Test
    void marksDevicesOnlineInOneBatchCallWithLatestReceivedAtPerDevice() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(identities.find("d2")).thenReturn(Optional.of(identity("d2")));

        processor.process(List.of(deliveryAt("1-0", "d1", 100), deliveryAt("2-0", "d1", 300),
                deliveryAt("3-0", "d2", 200)));

        verify(presence, times(1)).applyDataBatch(Map.of("d1", new PresenceStore.DataSeen(300L, PresenceStore.VIA_DIRECT),
                "d2", new PresenceStore.DataSeen(200L, PresenceStore.VIA_DIRECT)));
    }

    @Test
    void marksOnlineOnlyAfterAck() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));

        processor.process(List.of(deliveryAt("1-0", "d1", 100)));

        InOrder order = inOrder(bus, presence);
        order.verify(bus).ack(eq(GROUP), acked("1-0"));
        order.verify(presence).applyDataBatch(Map.of("d1", new PresenceStore.DataSeen(100L, PresenceStore.VIA_DIRECT)));
    }

    @Test
    void doesNotMarkOnlineWhenMessageIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.empty());

        processor.process(List.of(deliveryAt("1-0", "d1", 100)));

        verify(presence, never()).applyDataBatch(any());
    }

    @Test
    void presenceFailureDoesNotFailOrRetryProcessing() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        doThrow(new RedisConnectionFailureException("down")).when(presence).applyDataBatch(any());

        processor.process(List.of(deliveryAt("1-0", "d1", 100)));

        verify(bus, times(1)).ack(eq(GROUP), acked("1-0"));
        verify(presence, times(1)).applyDataBatch(any());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void retriesWriteInPlaceUntilInfluxRecovers() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(writer.write(anyList()))
                .thenThrow(new TelemetryUnavailableException(new RuntimeException("down")))
                .thenThrow(new TelemetryUnavailableException(new RuntimeException("down")))
                .thenReturn(WriteResult.ok());

        processor.process(List.of(delivery("1-0", "d1")));

        verify(writer, times(3)).write(anyList());
        verify(bus, times(1)).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void retriesLatestUpdateOnRedisFailure() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        doThrow(new RedisConnectionFailureException("down")).doNothing().when(latest).updateBatch(anyList());

        processor.process(List.of(delivery("1-0", "d1")));

        verify(latest, times(2)).updateBatch(anyList());
        verify(writer, times(1)).write(anyList());
        verify(bus, times(1)).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void unexpectedFailureDeadLettersOnlyThatMessage() {
        when(identities.find("good")).thenReturn(Optional.of(identity("good")));
        when(identities.find("bad")).thenThrow(new IllegalStateException("boom"));
        Delivery a = delivery("1-0", "good");
        Delivery bad = delivery("2-0", "bad");
        Delivery c = delivery("3-0", "good");

        processor.process(List.of(a, bad, c));

        verifyDeadLettered(bad, "PROCESSING_ERROR");
        verify(bus, times(1)).recordDead(any(), anyString(), anyMap());
        verify(writer, times(1)).write(anyList());
        verify(bus).ack(eq(GROUP), acked("1-0", "3-0"));
    }

    @Test
    void interruptDuringBackoffAbortsWithoutAck() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(writer.write(anyList())).thenThrow(new TelemetryUnavailableException(new RuntimeException("down")));

        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> processor.process(List.of(delivery("1-0", "d1"))))
                    .isInstanceOf(ProcessingAbortedException.class);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }

        verify(bus, never()).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void permanentDataAccessFailureInLookupIsNotRetried() {
        when(identities.find("good")).thenReturn(Optional.of(identity("good")));
        when(identities.find("bad")).thenThrow(new BadSqlGrammarException("q", "select", new java.sql.SQLException("x")));
        Delivery bad = delivery("2-0", "bad");

        processor.process(List.of(delivery("1-0", "good"), bad, delivery("3-0", "good")));

        // 批量预取时失败一次，退回逐条查询时再失败一次；均不重试（不可恢复）
        verify(identities, times(2)).find("bad");
        verifyDeadLettered(bad, "PROCESSING_ERROR");
        verify(bus, times(1)).recordDead(any(), anyString(), anyMap());
        verify(bus).ack(eq(GROUP), acked("1-0", "3-0"));
    }

    @Test
    void permanentRedisFailureInLatestUpdateDeadLettersOnlyThatItem() {
        when(identities.find(anyString())).thenAnswer(i -> Optional.of(identity(i.getArgument(0))));
        // 批量提交整体失败（不可恢复）后退回逐条，只有 bad 那条失败
        doThrow(new RedisSystemException("WRONGTYPE", new RuntimeException("WRONGTYPE")))
                .when(latest).updateBatch(anyList());
        doThrow(new RedisSystemException("WRONGTYPE", new RuntimeException("WRONGTYPE")))
                .when(latest).update(eq("bad"), anyLong(), any());
        Delivery bad = delivery("2-0", "bad");

        processor.process(List.of(delivery("1-0", "good"), bad, delivery("3-0", "good")));

        verify(latest, times(1)).update(eq("bad"), anyLong(), any());
        verifyDeadLettered(bad, "PROCESSING_ERROR");
        verify(bus).ack(eq(GROUP), acked("1-0", "3-0"));
    }

    @Test
    void nonRecoverableWriteFailureLeavesPropertiesUnackedForRedelivery() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(writer.write(anyList())).thenThrow(new IllegalStateException("InfluxDB rejected the write request itself"));

        assertThatThrownBy(() -> processor.process(List.of(delivery("1-0", "d1"))))
                .isInstanceOf(IllegalStateException.class);

        verify(writer, times(1)).write(anyList());
        verify(bus, never()).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void unknownCodecDeadLettersWholeMessage() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(thingModels.find("pk")).thenReturn(Optional.of(new ProductProfile("gone", Map.of())));
        Delivery d = delivery("1-0", "d1");

        processor.process(List.of(d));

        verifyDeadLettered(d, "UNKNOWN_CODEC");
        verify(writer, never()).write(anyList());
    }

    @Test
    void deviceOfADisabledTenantIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 1L, "ENABLED", "h", "s", "pk", "DISABLED")));
        Delivery d = delivery("1-0", "d1");

        processor.process(List.of(d));

        verifyDeadLettered(d, "TENANT_DISABLED");
        verify(writer, never()).write(anyList());
    }

    @Test
    void tenantIsCheckedBeforeTheDevice() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 1L, "DISABLED", "h", "s", "pk", "DISABLED")));
        Delivery d = delivery("1-0", "d1");

        processor.process(List.of(d));

        verifyDeadLettered(d, "TENANT_DISABLED");
        verify(writer, never()).write(anyList());
    }

    @Test
    void missingProductProfileIsUnknownDevice() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(thingModels.find("pk")).thenReturn(Optional.empty());
        Delivery d = delivery("1-0", "d1");

        processor.process(List.of(d));

        verifyDeadLettered(d, "UNKNOWN_DEVICE");
    }

    @Test
    void withoutModelNumbersAreWrittenAsDouble() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        decodes(Map.of("Ua", 220L));

        processor.process(List.of(delivery("1-0", "d1")));

        verify(writer).write(argThat(points -> points.getFirst().fields().equals(Map.of("Ua", 220.0))));
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void partiallyRejectedMessageWritesValidFieldsRecordsRejectionThenAcks() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        useModel(doubleSpec("Ua"));
        decodes(Map.of("Ua", 1.0, "Zz", 2L));
        Delivery d = delivery("1-0", "d1");

        processor.process(List.of(d));

        verify(writer).write(argThat(points -> points.getFirst().fields().equals(Map.of("Ua", 1.0))));
        InOrder order = inOrder(latest, bus);
        order.verify(latest).updateBatch(argThat(l -> l.size() == 1 && l.getFirst().deviceKey().equals("d1")
                && l.getFirst().params().equals(Map.of("Ua", 1.0))));
        order.verify(bus).recordDead(eq(d), eq("FIELD_REJECTED"),
                argThat(m -> m.get("rejected").contains("\"field\":\"Zz\"") && m.get("rejected").contains("UNDEFINED")));
        order.verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, times(1)).recordDead(any(), anyString(), anyMap());
        assertThat(counter("conduit.pipeline.rejected_fields", "UNDEFINED")).isEqualTo(1.0);
        assertThat(counter("conduit.pipeline.dead", "FIELD_REJECTED")).isZero();
    }

    @Test
    void fullyRejectedMessageIsDeadLetteredWithDetailsAndNotWritten() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        useModel(doubleSpec("Ua"));
        decodes(Map.of("Ua", "abc"));
        Delivery d = delivery("1-0", "d1");

        processor.process(List.of(d));

        verify(bus).recordDead(eq(d), eq("FIELD_REJECTED"), argThat(m -> m.get("rejected").contains("TYPE_MISMATCH")));
        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(writer, never()).write(anyList());
        assertThat(counter("conduit.pipeline.rejected_fields", "TYPE_MISMATCH")).isEqualTo(1.0);
        assertThat(counter("conduit.pipeline.dead", "FIELD_REJECTED")).isEqualTo(1.0);
    }

    @Test
    void thingModelLookupFailureIsRetriedInPlace() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(thingModels.find("pk"))
                .thenThrow(new DataAccessResourceFailureException("db down"))
                .thenReturn(Optional.of(new ProductProfile("standard-json", Map.of())));

        processor.process(List.of(delivery("1-0", "d1")));

        verify(thingModels, times(2)).find("pk");
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void dbOutageWrappedByMyBatisIsRetriedInPlace() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(thingModels.find("pk"))
                .thenThrow(new MyBatisSystemException(
                        new PersistenceException(new CannotGetJdbcConnectionException("down"))))
                .thenReturn(Optional.of(new ProductProfile("standard-json", Map.of())));

        processor.process(List.of(delivery("1-0", "d1")));

        verify(thingModels, times(2)).find("pk");
        verify(writer).write(anyList());
        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
        verify(bus, never()).deadLetter(anyString(), any(), anyString());
    }

    @Test
    void transientAckFailureAfterDeadRecordDoesNotDuplicateTheRecord() {
        Delivery d = delivery("1-0", "ghost");
        when(identities.find("ghost")).thenReturn(Optional.empty());
        doThrow(new RedisConnectionFailureException("down")).doNothing().when(bus).ack(eq(GROUP), acked("1-0"));

        processor.process(List.of(d));

        verify(bus, times(1)).recordDead(d, "UNKNOWN_DEVICE", Map.of());
        verify(bus, times(2)).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void identitiesAreLookedUpOncePerBatchAndLatestUpdatedOncePerBatch() {
        when(identities.find(anyString())).thenAnswer(i -> Optional.of(identity(i.getArgument(0))));

        processor.process(List.of(delivery("1-0", "d1"), delivery("2-0", "d2"), delivery("3-0", "d1")));

        verify(identities, times(1)).findAll(argThat(c -> c.stream().distinct().count() == 2 && c.size() == 2));
        // 逐条的 find 只在 findAll 的桩内部被调用（每个去重设备一次），处理循环本身不再逐条查身份
        verify(identities, times(1)).find("d1");
        // d1 的两条 ts 与测点相同，前一条被后一条完全覆盖，合并后批量调用只剩 d2 与 d1 各一次（LatestCoalescer）
        verify(latest, times(1)).updateBatch(argThat(l -> l.size() == 2
                && l.get(0).deviceKey().equals("d2") && l.get(1).deviceKey().equals("d1")));
        verify(latest, never()).update(anyString(), anyLong(), any());
        // 被合并掉的 1-0 仍然要 ACK：它已写入 InfluxDB，最新值贡献已被 3-0 覆盖
        verify(bus).ack(eq(GROUP), acked("1-0", "2-0", "3-0"));
    }

    @Test
    void badLatestParametersDeadLetterOnlyThatMessageAndTheRestAreBatched() {
        when(identities.find(anyString())).thenAnswer(i -> Optional.of(identity(i.getArgument(0))));
        when(decoder.decode(any(), any()))
                .thenReturn(new DecodedPayload(1L, Map.of("Ua", 1.0)))
                .thenReturn(new DecodedPayload(1L, Map.of("__last", 1.0)))
                .thenReturn(new DecodedPayload(1L, Map.of("Ua", 2.0)));
        Delivery good1 = delivery("1-0", "d1");
        Delivery reserved = delivery("2-0", "d2");
        Delivery good2 = delivery("3-0", "d3");

        processor.process(List.of(good1, reserved, good2));

        verifyDeadLettered(reserved, "PROCESSING_ERROR");
        verify(latest, times(1)).updateBatch(argThat(l -> l.size() == 2
                && l.get(0).deviceKey().equals("d1") && l.get(1).deviceKey().equals("d3")));
        verify(bus).ack(eq(GROUP), acked("1-0", "3-0"));
        verify(bus, times(1)).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void unknownDeviceInBatchIsDeadLetteredWithoutAffectingOthers() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(identities.find("ghost")).thenReturn(Optional.empty());
        Delivery ghost = delivery("2-0", "ghost");

        processor.process(List.of(delivery("1-0", "d1"), ghost, delivery("3-0", "d1")));

        verifyDeadLettered(ghost, "UNKNOWN_DEVICE");
        // d1 的两条 ts 与测点相同，合并为一次最新值调用；两条仍都 ACK
        verify(latest, times(1)).updateBatch(argThat(l -> l.size() == 1));
        verify(bus).ack(eq(GROUP), acked("1-0", "3-0"));
    }

    // ---- 入库端到端延迟 conduit.pipeline.ingest.latency ----

    private PipelineProcessor processorWithClock(long nowMillis) {
        PipelineProperties props = new PipelineProperties(true, GROUP, "c", 100,
                Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofSeconds(10), 5, 1);
        return new PipelineProcessor(bus, props, identities, thingModels, decoders, presenceHandler, writer,
                latest, presence, commands, shadows, credentials, otaProgress, otaInforms, meters, Duration.ofMillis(1), Duration.ofMillis(5), () -> nowMillis);
    }

    private io.micrometer.core.instrument.Timer ingestLatency() {
        return meters.find("conduit.pipeline.ingest.latency").timer();
    }

    @Test
    void recordsOneLatencySamplePerIngestedMessage() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        PipelineProcessor p = processorWithClock(10_000);

        p.process(List.of(deliveryAt("1-0", "d1", 9_000), deliveryAt("2-0", "d1", 9_500)));

        var t = ingestLatency();
        assertThat(t.count()).isEqualTo(2);
        assertThat(t.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isEqualTo(1_500.0);
    }

    @Test
    void deadLetteredMessagesDoNotRecordLatency() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(identities.find("ghost")).thenReturn(Optional.empty());
        PipelineProcessor p = processorWithClock(10_000);

        p.process(List.of(deliveryAt("1-0", "d1", 9_000), deliveryAt("2-0", "ghost", 9_000)));

        assertThat(ingestLatency().count()).isEqualTo(1);
    }

    @Test
    void clockDriftNeverProducesNegativeSample() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        PipelineProcessor p = processorWithClock(10_000);

        p.process(List.of(deliveryAt("1-0", "d1", 12_000)));

        var t = ingestLatency();
        assertThat(t.count()).isEqualTo(1);
        assertThat(t.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS)).isZero();
        assertThat(t.max(java.util.concurrent.TimeUnit.MILLISECONDS)).isZero();
    }

    @Test
    void replayPathDoesNotTouchLatencyMetric() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        processorWithClock(10_000);
        TelemetryIngestor ingestor = new TelemetryIngestor(identities, thingModels, decoders, writer, latest, meters);

        ingestor.prepare("1-0", deliveryAt("1-0", "d1", 1_000).message(), IngestSource.REPLAY);

        assertThat(ingestLatency().count()).isZero();
    }

    // ---- 指令回执与下发结果（COMMAND_REPLY / COMMAND_DISPATCH） ----

    private Delivery reply(String id, String dk, String payload) {
        RawMessage m = new RawMessage("pk", dk, MessageType.COMMAND_REPLY, payload.getBytes(StandardCharsets.UTF_8),
                1L, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    private Delivery dispatch(String id, String dk, CommandDispatch.Outcome outcome, String reason, long at) {
        RawMessage m = CommandDispatch.toMessage("pk", dk, "c-1", outcome, reason, at);
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    private double processed(String type) {
        var c = meters.find("conduit.pipeline.processed").tag("type", type).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void commandReplyIsAppliedWithTrustedTenantAndAcked() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 7L, "ENABLED", "h", "s", "pk",
                "ACTIVE")));
        when(commands.applyReply(anyLong(), anyString(), any())).thenReturn(true);

        processor.process(List.of(reply("1-0", "d1", "{\"id\":\"c-1\",\"code\":0,\"message\":\"ok\"}")));

        verify(commands).applyReply(7L, "d1", new CommandReplyParser.Reply("c-1", 0, "ok", null));
        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
        assertThat(processed("command_reply")).isEqualTo(1.0);
    }

    @Test
    void replyForUnknownCommandIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(commands.applyReply(anyLong(), anyString(), any())).thenReturn(false);
        Delivery d = reply("1-0", "d1", "{\"id\":\"c-other\",\"code\":0}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "UNKNOWN_COMMAND");
        assertThat(counter("conduit.pipeline.dead", "UNKNOWN_COMMAND")).isEqualTo(1.0);
        assertThat(processed("command_reply")).isZero();
    }

    @Test
    void invalidReplyIsDeadLetteredWithoutTouchingCommands() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        Delivery d = reply("1-0", "d1", "{\"id\":\"c-1\",\"code\":\"0\"}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "INVALID_REPLY");
        verify(commands, never()).applyReply(anyLong(), anyString(), any());
    }

    @Test
    void replyFromUnknownDeviceIsDeadLettered() {
        when(identities.find("ghost")).thenReturn(Optional.empty());
        Delivery d = reply("1-0", "ghost", "{\"id\":\"c-1\",\"code\":0}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "UNKNOWN_DEVICE");
        verify(commands, never()).applyReply(anyLong(), anyString(), any());
    }

    @Test
    void replyUpdateIsNotRetriedInPlaceWhenDatabaseIsDown() {
        // 不原地重试：该条不 ack、不进死信，留给认领重投；处理随即结束，不阻塞本 worker
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(commands.applyReply(anyLong(), anyString(), any()))
                .thenThrow(new CannotGetJdbcConnectionException("down"))
                .thenReturn(true);

        processor.process(List.of(reply("1-0", "d1", "{\"id\":\"c-1\",\"code\":1}")));

        verify(commands, times(1)).applyReply(anyLong(), anyString(), any());
        verify(bus, never()).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
        assertThat(processed("command_reply")).isZero();
    }

    @Test
    void databaseOutageOnCommandMessageDoesNotBlockPropertiesOfTheSameBatch() {
        when(identities.find(anyString())).thenAnswer(i -> Optional.of(identity(i.getArgument(0))));
        when(commands.applyReply(anyLong(), anyString(), any()))
                .thenThrow(new CannotGetJdbcConnectionException("down"));
        when(commands.applyDispatch(anyLong(), anyString(), any()))
                .thenThrow(new DataAccessResourceFailureException("down"));

        processor.process(List.of(
                reply("1-0", "d1", "{\"id\":\"c-1\",\"code\":0}"),
                delivery("2-0", "d2"),
                dispatch("3-0", "d3", CommandDispatch.Outcome.SENT, null, 1L)));

        // 属性照常写库并 ack；指令消息各只尝试一次，既不 ack 也不进死信
        verify(writer, times(1)).write(argThat(l -> l.size() == 1));
        verify(bus).ack(eq(GROUP), acked("2-0"));
        verify(bus, times(1)).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
        verify(commands, times(1)).applyReply(anyLong(), anyString(), any());
        verify(commands, times(1)).applyDispatch(anyLong(), anyString(), any());
    }

    @Test
    void commandMessagesAreProcessedAfterThePropertyWriteAndAck() {
        when(identities.find(anyString())).thenAnswer(i -> Optional.of(identity(i.getArgument(0))));
        when(commands.applyReply(anyLong(), anyString(), any())).thenReturn(true);

        processor.process(List.of(
                reply("1-0", "d1", "{\"id\":\"c-1\",\"code\":0}"),
                delivery("2-0", "d2")));

        InOrder order = inOrder(writer, bus, commands);
        order.verify(writer).write(anyList());
        order.verify(bus).ack(eq(GROUP), acked("2-0"));
        order.verify(commands).applyReply(anyLong(), anyString(), any());
        order.verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void commandIdentityLookupFailureLeavesTheCommandUnackedWithoutBlockingProperties() {
        // 只有指令消息的设备不在属性的批量预取里；它的身份查询遇可恢复错误时同样不原地重试
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        org.mockito.Mockito.doThrow(new CannotGetJdbcConnectionException("down"))
                .when(identities).findAll(argThat(keys -> keys != null && keys.contains("d9")));

        processor.process(List.of(
                delivery("1-0", "d1"),
                reply("2-0", "d9", "{\"id\":\"c-1\",\"code\":0}")));

        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, times(1)).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
        verify(commands, never()).applyReply(anyLong(), anyString(), any());
    }

    @Test
    void commandDispatchIsAppliedAndAcked() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(commands.applyDispatch(anyLong(), anyString(), any())).thenReturn(true);

        processor.process(List.of(dispatch("1-0", "d1", CommandDispatch.Outcome.NOT_SENT, "NO_SUBSCRIBER", 123L)));

        verify(commands).applyDispatch(1L, "d1",
                new CommandDispatch.Parsed("c-1", CommandDispatch.Outcome.NOT_SENT, "NO_SUBSCRIBER", 123L));
        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
        assertThat(processed("command_dispatch")).isEqualTo(1.0);
    }

    @Test
    void dispatchForUnknownCommandIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(commands.applyDispatch(anyLong(), anyString(), any())).thenReturn(false);
        Delivery d = dispatch("1-0", "d1", CommandDispatch.Outcome.SENT, null, 1L);

        processor.process(List.of(d));

        verifyDeadLettered(d, "UNKNOWN_COMMAND");
    }

    @Test
    void malformedDispatchIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        RawMessage m = new RawMessage("pk", "d1", MessageType.COMMAND_DISPATCH, null, 1L,
                Map.of("commandId", "c-1", "outcome", "MAYBE", "at", "1"));
        Delivery d = new Delivery(STREAM, "1-0", RawMessageCodec.toFields(m), 1);

        processor.process(List.of(d));

        verifyDeadLettered(d, "MALFORMED_ENVELOPE");
        verify(commands, never()).applyDispatch(anyLong(), anyString(), any());
    }

    @Test
    void dispatchUpdateIsNotRetriedInPlaceWhenDatabaseIsDown() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(commands.applyDispatch(anyLong(), anyString(), any()))
                .thenThrow(new DataAccessResourceFailureException("down"))
                .thenReturn(true);

        processor.process(List.of(dispatch("1-0", "d1", CommandDispatch.Outcome.SENT, null, 1L)));

        verify(commands, times(1)).applyDispatch(anyLong(), anyString(), any());
        verify(bus, never()).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void redeliveredCommandIsAppliedOnceTheDatabaseIsBack() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(commands.applyDispatch(anyLong(), anyString(), any()))
                .thenThrow(new DataAccessResourceFailureException("down"))
                .thenReturn(true);
        Delivery first = dispatch("1-0", "d1", CommandDispatch.Outcome.SENT, null, 1L);

        processor.process(List.of(first));
        processor.process(List.of(new Delivery(STREAM, "1-0", first.fields(), 2)));

        verify(bus, times(1)).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void commandMessagesDoNotSlowDownThePropertyBatch() {
        when(identities.find(anyString())).thenAnswer(i -> Optional.of(identity(i.getArgument(0))));
        when(commands.applyReply(anyLong(), anyString(), any())).thenReturn(true);
        when(commands.applyDispatch(anyLong(), anyString(), any())).thenReturn(true);

        processor.process(List.of(
                delivery("1-0", "d1"),
                reply("2-0", "d2", "{\"id\":\"c-1\",\"code\":0}"),
                delivery("3-0", "d3"),
                dispatch("4-0", "d4", CommandDispatch.Outcome.SENT, null, 1L)));

        // 属性仍是一批、一次写入；属性的身份整批一次预取，指令消息的设备在属性写完后另查一次
        verify(writer, times(1)).write(argThat(l -> l.size() == 2));
        verify(identities, times(1)).findAll(argThat(keys -> keys.size() == 2 && keys.containsAll(List.of("d1", "d3"))));
        verify(identities, times(1)).findAll(argThat(keys -> keys.size() == 2 && keys.containsAll(List.of("d2", "d4"))));
        InOrder order = inOrder(bus);
        order.verify(bus).ack(eq(GROUP), acked("1-0", "3-0"));
        order.verify(bus).ack(eq(GROUP), acked("2-0", "4-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void replyThatKeepsLosingTheRaceIsLeftUnackedForRedelivery() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(commands.applyReply(anyLong(), anyString(), any()))
                .thenThrow(new org.springframework.dao.OptimisticLockingFailureException("lost race"));

        processor.process(List.of(reply("1-0", "d1", "{\"id\":\"c-1\",\"code\":0}")));

        verify(commands, times(1)).applyReply(anyLong(), anyString(), any());
        verify(bus, never()).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void unexpectedCommandFailureIsDeadLetteredAsProcessingError() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(commands.applyReply(anyLong(), anyString(), any())).thenThrow(new IllegalStateException("bug"));
        Delivery d = reply("1-0", "d1", "{\"id\":\"c-1\",\"code\":0}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "PROCESSING_ERROR");
    }

    // ---- 设备影子（SHADOW）与上线补发 ----

    private Delivery shadowMsg(String id, String dk, String payload) {
        RawMessage m = new RawMessage("pk", dk, MessageType.SHADOW, payload.getBytes(StandardCharsets.UTF_8), 1L,
                Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    private Delivery connectedEvent(String id, String dk) {
        RawMessage m = new RawMessage("pk", dk, MessageType.PRESENCE_CONNECTED,
                "{\"connected_at\":1}".getBytes(StandardCharsets.UTF_8), 1L, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    @Test
    void shadowAckIsHandledWithTrustedTenantAfterPropertiesAndAcked() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 7L, "ENABLED", "h", "s",
                "pk-real", "ACTIVE")));
        when(identities.find("d2")).thenReturn(Optional.of(identity("d2")));

        processor.process(List.of(
                shadowMsg("1-0", "d1", "{\"method\":\"ack\",\"version\":3,\"code\":0}"),
                delivery("2-0", "d2")));

        InOrder order = inOrder(writer, bus, shadows);
        order.verify(writer).write(anyList());
        order.verify(bus).ack(eq(GROUP), acked("2-0"));
        order.verify(shadows).handle(7L, "pk-real", "d1",
                new ShadowMessage(ShadowMessage.Method.ACK, 3, 0, null, null), DownlinkRoute.DIRECT);
        order.verify(bus).ack(eq(GROUP), acked("1-0"));
        assertThat(processed("shadow")).isEqualTo(1.0);
    }

    @Test
    void invalidShadowIsDeadLetteredWithoutTouchingShadows() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        Delivery d = shadowMsg("1-0", "d1", "{\"method\":\"set\"}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "INVALID_SHADOW");
        verify(shadows, never()).handle(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void shadowDecodeErrorFromHandlerIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        doThrow(new DecodeException(DeadReason.INVALID_SHADOW, "ahead")).when(shadows)
                .handle(anyLong(), anyString(), anyString(), any(), any());
        Delivery d = shadowMsg("1-0", "d1", "{\"method\":\"ack\",\"version\":99,\"code\":0}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "INVALID_SHADOW");
    }

    @Test
    void shadowFromDisabledDeviceIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 1L, "DISABLED", "h", "s", "pk",
                "ACTIVE")));
        Delivery d = shadowMsg("1-0", "d1", "{\"method\":\"get\"}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "DEVICE_DISABLED");
        verify(shadows, never()).handle(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void shadowUpdateIsNotRetriedInPlaceWhenDatabaseIsDown() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        doThrow(new CannotGetJdbcConnectionException("down")).when(shadows)
                .handle(anyLong(), anyString(), anyString(), any(), any());

        processor.process(List.of(shadowMsg("1-0", "d1", "{\"method\":\"ack\",\"version\":1,\"code\":0}")));

        verify(shadows, times(1)).handle(anyLong(), anyString(), anyString(), any(), any());
        verify(bus, never()).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void invalidShadowIsDeadLetteredEvenWhileIdentityLookupIsDown() {
        doThrow(new CannotGetJdbcConnectionException("down")).when(identities).findAll(any());
        Delivery bad = shadowMsg("1-0", "d1", "not json");
        Delivery good = shadowMsg("2-0", "d1", "{\"method\":\"get\"}");

        processor.process(List.of(bad, good));

        verifyDeadLettered(bad, "INVALID_SHADOW");
        verify(bus, never()).ack(eq(GROUP), acked("2-0"));
        verify(shadows, never()).handle(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void unknownMessageTypeIsDeadLettered() {
        // 旧 server 不认识的类型在信封层面就无法解析为 MessageType，进 MALFORMED_ENVELOPE；EVENT 等已知但不支持的类型进 UNSUPPORTED_TYPE
        RawMessage m = new RawMessage("pk", "d1", MessageType.EVENT, "{}".getBytes(StandardCharsets.UTF_8), 1L,
                Map.of());
        Delivery d = new Delivery(STREAM, "1-0", RawMessageCodec.toFields(m), 1);

        processor.process(List.of(d));

        verifyDeadLettered(d, "UNSUPPORTED_TYPE");
    }

    @Test
    void connectedEventTriggersShadowAfterPresenceIsAcked() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 7L, "ENABLED", "h", "s",
                "pk-real", "ACTIVE")));

        processor.process(List.of(connectedEvent("1-0", "d1")));

        InOrder order = inOrder(presenceHandler, bus, shadows);
        order.verify(presenceHandler).handle(any());
        order.verify(bus).ack(eq(GROUP), acked("1-0"));
        order.verify(shadows).onConnected(7L, Map.of("d1", "pk-real"));
    }

    @Test
    void connectedEventIsNotTriggeredWhenSameBatchServedGet() {
        // 设备上线后立即 get：同批的 get 已下发当前版本，上线补发跳过该设备，避免一次重连发两份
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 7L, "ENABLED", "h", "s",
                "pk-real", "ACTIVE")));
        when(identities.find("d2")).thenReturn(Optional.of(new DeviceIdentity("d2", 7L, "ENABLED", "h", "s",
                "pk-real", "ACTIVE")));
        when(shadows.handle(anyLong(), anyString(), anyString(), any(), any())).thenReturn(true);

        processor.process(List.of(connectedEvent("1-0", "d1"), connectedEvent("2-0", "d2"),
                shadowMsg("3-0", "d1", "{\"method\":\"get\"}")));

        verify(shadows).handle(7L, "pk-real", "d1", new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null),
                DownlinkRoute.DIRECT);
        verify(shadows).onConnected(7L, Map.of("d2", "pk-real"));
        verify(shadows, never()).onConnected(eq(7L), argThat((Map<String, String> m) -> m.containsKey("d1")));
    }

    @Test
    void throttledGetDoesNotSuppressConnectTrigger() {
        // get 被节流（没有下发）：上次下发可能发给了已失效的连接而丢失，同批的上线补发照常进行（RECONNECT 不看节流与退避）
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 7L, "ENABLED", "h", "s",
                "pk-real", "ACTIVE")));
        when(shadows.handle(anyLong(), anyString(), anyString(), any(), any())).thenReturn(false);

        processor.process(List.of(connectedEvent("1-0", "d1"), shadowMsg("2-0", "d1", "{\"method\":\"get\"}")));

        verify(shadows).handle(7L, "pk-real", "d1", new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null),
                DownlinkRoute.DIRECT);
        verify(shadows).onConnected(7L, Map.of("d1", "pk-real"));
        verify(bus).ack(eq(GROUP), acked("2-0"));
    }

    @Test
    void failedGetDoesNotSuppressConnectTrigger() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 7L, "ENABLED", "h", "s",
                "pk-real", "ACTIVE")));
        doThrow(new CannotGetJdbcConnectionException("down")).when(shadows)
                .handle(anyLong(), anyString(), anyString(), any(), any());

        processor.process(List.of(connectedEvent("1-0", "d1"), shadowMsg("2-0", "d1", "{\"method\":\"get\"}")));

        verify(shadows).onConnected(7L, Map.of("d1", "pk-real"));
    }

    @Test
    void connectedEventOfDisabledDeviceDoesNotTriggerShadow() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 7L, "DISABLED", "h", "s",
                "pk", "ACTIVE")));
        when(identities.find("d2")).thenReturn(Optional.of(new DeviceIdentity("d2", 7L, "ENABLED", "h", "s",
                "pk", "DISABLED")));

        processor.process(List.of(connectedEvent("1-0", "d1"), connectedEvent("2-0", "d2")));

        verify(shadows, never()).onConnected(anyLong(), anyMap());
        verify(bus).ack(eq(GROUP), acked("1-0", "2-0"));
    }

    @Test
    void shadowTriggerFailureDoesNotBlockPresenceOrAck() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        doThrow(new IllegalStateException("downlink down")).when(shadows).onConnected(anyLong(), anyMap());

        processor.process(List.of(connectedEvent("1-0", "d1")));

        verify(presenceHandler).handle(any());
        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void shadowTriggerIdentityLookupFailureDoesNotBlockPresenceOrAck() {
        doThrow(new CannotGetJdbcConnectionException("down")).when(identities).findAll(any());

        processor.process(List.of(connectedEvent("1-0", "d1")));

        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(shadows, never()).onConnected(anyLong(), anyMap());
    }

    @Test
    void disconnectedEventDoesNotTriggerShadow() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        RawMessage m = new RawMessage("pk", "d1", MessageType.PRESENCE_DISCONNECTED,
                "{\"disconnected_at\":1}".getBytes(StandardCharsets.UTF_8), 1L, Map.of());

        processor.process(List.of(new Delivery(STREAM, "1-0", RawMessageCodec.toFields(m), 1)));

        verify(shadows, never()).onConnected(anyLong(), anyMap());
    }

    // ---- 凭据轮换确认（CREDENTIAL_ACK，V0.4-B） ----

    private Delivery credentialAck(String id, String dk, String payload) {
        RawMessage m = new RawMessage("pk", dk, MessageType.CREDENTIAL_ACK, payload.getBytes(StandardCharsets.UTF_8),
                1L, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    @Test
    void credentialAckHandledAfterPropertiesAcked() {
        when(identities.find("d1")).thenReturn(Optional.of(new DeviceIdentity("d1", 7L, "ENABLED", "h", "s", "pk",
                "ACTIVE")));
        when(identities.find("d2")).thenReturn(Optional.of(identity("d2")));
        when(credentials.apply(anyLong(), anyString(), any())).thenReturn(true);

        processor.process(List.of(
                credentialAck("1-0", "d1", "{\"id\":\"r-1\",\"code\":0}"),
                delivery("2-0", "d2")));

        InOrder order = inOrder(writer, bus, credentials);
        order.verify(writer).write(anyList());
        order.verify(bus).ack(eq(GROUP), acked("2-0"));
        order.verify(credentials).apply(7L, "d1", new CredentialAckParser.CredentialAck("r-1", 0, null));
        order.verify(bus).ack(eq(GROUP), acked("1-0"));
        assertThat(processed("credential_ack")).isEqualTo(1.0);
    }

    @Test
    void credentialAckForUnknownRotationIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        when(credentials.apply(anyLong(), anyString(), any())).thenReturn(false);
        Delivery d = credentialAck("1-0", "d1", "{\"id\":\"r-x\",\"code\":0}");

        processor.process(List.of(d));

        verify(bus).recordDead(d, "UNKNOWN_ROTATION", Map.of());
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void invalidCredentialAckIsDeadLetteredEvenWhileIdentityLookupIsDown() {
        doThrow(new CannotGetJdbcConnectionException("down")).when(identities).findAll(any());
        Delivery bad = credentialAck("1-0", "d1", "{\"code\":0}");
        Delivery good = credentialAck("2-0", "d1", "{\"id\":\"r-1\",\"code\":0}");

        processor.process(List.of(bad, good));

        verifyDeadLettered(bad, "INVALID_CREDENTIAL_ACK");
        verify(bus, never()).ack(eq(GROUP), acked("2-0"));
        verify(credentials, never()).apply(anyLong(), anyString(), any());
    }

    @Test
    void credentialAckIsNotRetriedInPlaceWhenDatabaseIsDown() {
        when(identities.find("d1")).thenReturn(Optional.of(identity("d1")));
        doThrow(new CannotGetJdbcConnectionException("down")).when(credentials).apply(anyLong(), anyString(), any());

        processor.process(List.of(credentialAck("1-0", "d1", "{\"id\":\"r-1\",\"code\":0}")));

        verify(credentials, times(1)).apply(anyLong(), anyString(), any());
        verify(bus, never()).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    // ---- OTA 上报（V0.4-C） ----

    private Delivery ota(String id, String dk, String payload) {
        RawMessage m = new RawMessage("pk", dk, MessageType.OTA, payload.getBytes(StandardCharsets.UTF_8), 1L, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    /** 带设备 id 的可信身份（inform 按设备 id 批量更新）。 */
    private static DeviceIdentity otaIdentity(String dk, long deviceId, long tenantId) {
        return new DeviceIdentity(deviceId, dk, tenantId, "ENABLED", "h", "s", "pk", "ACTIVE", null, null, null);
    }

    @Test
    void otaHandledAfterPropertiesAcked() {
        when(identities.find("d1")).thenReturn(Optional.of(otaIdentity("d1", 11L, 7L)));
        when(identities.find("d2")).thenReturn(Optional.of(identity("d2")));
        when(identities.find("d3")).thenReturn(Optional.of(otaIdentity("d3", 13L, 8L)));
        when(otaProgress.apply(anyLong(), anyString(), any())).thenReturn(true);

        processor.process(List.of(
                ota("1-0", "d1", "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"DOWNLOADING\",\"percent\":5}"),
                delivery("2-0", "d2"),
                ota("3-0", "d3", "{\"method\":\"inform\",\"version\":\"1.2.0\"}"),
                ota("4-0", "d1", "{\"method\":\"inform\",\"version\":\"1.0.0\"}")));

        InOrder order = inOrder(writer, bus, otaProgress, otaInforms);
        order.verify(writer).write(anyList());
        order.verify(bus).ack(eq(GROUP), acked("2-0"));
        order.verify(otaProgress).apply(7L, "d1", new OtaMessage.Progress("u-1", "DOWNLOADING", 5, null, null));
        // inform 在逐条循环之后按批一次处理
        order.verify(otaInforms).applyAll(List.of(new InformItem(8L, 13L, "d3", "1.2.0"),
                new InformItem(7L, 11L, "d1", "1.0.0")));
        order.verify(bus).ack(eq(GROUP), acked("1-0", "3-0", "4-0"));
        verify(otaInforms, times(1)).applyAll(anyList());
        assertThat(processed("ota_progress")).isEqualTo(1.0);
        assertThat(processed("ota_inform")).isEqualTo(2.0);
    }

    @Test
    void informFailureLeavesInformDeliveriesUnacked() {
        when(identities.find("d1")).thenReturn(Optional.of(otaIdentity("d1", 11L, 7L)));
        when(otaProgress.apply(anyLong(), anyString(), any())).thenReturn(true);
        doThrow(new CannotGetJdbcConnectionException("down")).when(otaInforms).applyAll(anyList());

        processor.process(List.of(
                ota("1-0", "d1", "{\"method\":\"inform\",\"version\":\"1.2.0\"}"),
                ota("2-0", "d1", "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"INSTALLING\"}")));

        verify(otaInforms, times(1)).applyAll(anyList());
        verify(bus).ack(eq(GROUP), acked("2-0"));
        verify(bus, never()).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).ack(eq(GROUP), argThat(ds -> ds.stream().anyMatch(d -> d.id().equals("1-0"))));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void unexpectedInformFailureDeadLettersInformDeliveries() {
        when(identities.find("d1")).thenReturn(Optional.of(otaIdentity("d1", 11L, 7L)));
        doThrow(new BadSqlGrammarException("x", "sql", new java.sql.SQLException("bad"))).when(otaInforms)
                .applyAll(anyList());
        Delivery d = ota("1-0", "d1", "{\"method\":\"inform\",\"version\":\"1.2.0\"}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "PROCESSING_ERROR");
    }

    @Test
    void otaProgressForUnknownUpgradeIsDeadLettered() {
        when(identities.find("d1")).thenReturn(Optional.of(otaIdentity("d1", 11L, 7L)));
        when(otaProgress.apply(anyLong(), anyString(), any())).thenReturn(false);
        Delivery d = ota("1-0", "d1", "{\"method\":\"progress\",\"id\":\"u-x\",\"step\":\"DOWNLOADING\"}");

        processor.process(List.of(d));

        verifyDeadLettered(d, "UNKNOWN_UPGRADE");
        verify(otaInforms, never()).applyAll(anyList());
    }

    @Test
    void invalidOtaIsDeadLetteredEvenWhileIdentityLookupIsDown() {
        doThrow(new CannotGetJdbcConnectionException("down")).when(identities).findAll(any());
        Delivery bad = ota("1-0", "d1", "{\"method\":\"reboot\"}");
        Delivery good = ota("2-0", "d1", "{\"method\":\"inform\",\"version\":\"1.2.0\"}");

        processor.process(List.of(bad, good));

        verifyDeadLettered(bad, "INVALID_OTA");
        verify(bus, never()).ack(eq(GROUP), acked("2-0"));
        verify(otaInforms, never()).applyAll(anyList());
    }

    @Test
    void otaProgressIsNotRetriedInPlaceWhenDatabaseIsDown() {
        when(identities.find("d1")).thenReturn(Optional.of(otaIdentity("d1", 11L, 7L)));
        doThrow(new CannotGetJdbcConnectionException("down")).when(otaProgress).apply(anyLong(), anyString(), any());

        processor.process(List.of(ota("1-0", "d1",
                "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"DOWNLOADING\"}")));

        verify(otaProgress, times(1)).apply(anyLong(), anyString(), any());
        verify(bus, never()).ack(anyString(), anyList());
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    /** 匹配按给定 id 顺序确认的那批投递（总线按投递确认，测试只关心 id）。 */
    private static List<Delivery> acked(String... ids) {
        List<String> expected = List.of(ids);
        return argThat(ds -> ds != null && ds.stream().map(Delivery::id).toList().equals(expected));
    }
}
