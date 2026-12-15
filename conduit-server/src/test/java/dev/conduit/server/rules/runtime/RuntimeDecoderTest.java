package dev.conduit.server.rules.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.pipeline.codec.DecodedPayload;
import dev.conduit.server.pipeline.codec.DecoderRegistry;
import dev.conduit.server.pipeline.codec.PayloadDecoder;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.telemetry.TelemetryWriter;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.ThingModelCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 运行时解码器的单元测试：批量取身份后按入库同一规则解码；身份缺失、租户停用、解码失败跳过并按原因计数；
 * 上下线事件原样带类型与事件时间交给处理器。
 */
class RuntimeDecoderTest {

    DeviceIdentityLookup identities = mock(DeviceIdentityLookup.class);
    ThingModelCache thingModels = mock(ThingModelCache.class);
    DecoderRegistry decoders = mock(DecoderRegistry.class);
    PayloadDecoder decoder = mock(PayloadDecoder.class);
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    RuntimeDecoder runtimeDecoder;
    final Map<String, DeviceIdentity> known = new HashMap<>();

    @BeforeEach
    void setUp() {
        TelemetryIngestor ingestor = new TelemetryIngestor(identities, thingModels, decoders,
                mock(TelemetryWriter.class), mock(LatestValueStore.class), meters);
        when(identities.findAll(anyCollection())).thenAnswer(inv -> {
            Map<String, DeviceIdentity> out = new HashMap<>();
            for (Object k : (java.util.Collection<?>) inv.getArgument(0)) {
                DeviceIdentity id = known.get(k);
                if (id != null) {
                    out.put((String) k, id);
                }
            }
            return out;
        });
        known.put("d1", new DeviceIdentity("d1", 7L, "ENABLED", "v", "s", "pk", "ACTIVE"));
        when(thingModels.find("pk")).thenReturn(Optional.of(new ProductProfile("standard-json", Map.of())));
        when(decoders.find("standard-json")).thenReturn(Optional.of(decoder));
        when(decoder.decode(any(), any())).thenReturn(new DecodedPayload(1760400000000L, Map.of("Ua", 220.5)));
        runtimeDecoder = new RuntimeDecoder(ingestor, new RuleRuntimeMetrics(meters), new ObjectMapper());
    }

    private static MapRecord<String, String, String> record(String id, String deviceKey, MessageType type,
                                                           String payload) {
        RawMessage m = new RawMessage("pk", deviceKey, type, payload.getBytes(StandardCharsets.UTF_8),
                1760400000123L, Map.of());
        return StreamRecords.newRecord().in("conduit:stream:up:e1:0").withId(RecordId.of(id))
                .ofMap(RawMessageCodec.toFields(m));
    }

    private double skipped(String reason) {
        var c = meters.find("conduit.rules.runtime.skipped").tag("reason", reason).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void propertyIsDecodedLikeIngest() {
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(
                List.of(record("1-0", "d1", MessageType.PROPERTY, "{}")));
        assertThat(out).hasSize(1);
        DeviceEvent e = out.get(0).event();
        assertThat(out.get(0).skip()).isNull();
        assertThat(e.streamId()).isEqualTo("1-0");
        assertThat(e.tenantId()).isEqualTo(7L);
        assertThat(e.deviceKey()).isEqualTo("d1");
        assertThat(e.type()).isEqualTo(MessageType.PROPERTY);
        assertThat(e.ts()).isEqualTo(1760400000000L);
        assertThat(e.receivedAt()).isEqualTo(1760400000123L);
        assertThat(e.properties()).containsEntry("Ua", 220.5);
        // 规则来源不计入入库的被拒测点指标
        assertThat(meters.find("conduit.pipeline.rejected_fields").counters()).isEmpty();
    }

    @Test
    void unknownDeviceIsSkippedAndCounted() {
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                record("1-0", "ghost", MessageType.PROPERTY, "{}"),
                record("2-0", "d1", MessageType.PROPERTY, "{}")));
        assertThat(out).hasSize(2);
        assertThat(out.get(0).event()).isNull();
        assertThat(out.get(0).skip()).isEqualTo(RuntimeDecoder.SkipReason.UNKNOWN_DEVICE);
        assertThat(out.get(0).id()).isEqualTo("1-0");
        assertThat(out.get(1).event()).isNotNull();
        assertThat(skipped("UNKNOWN_DEVICE")).isEqualTo(1.0);
    }

    @Test
    void disabledTenantSkipped() {
        known.put("d2", new DeviceIdentity("d2", 8L, "ENABLED", "v", "s", "pk", "DISABLED"));
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                record("1-0", "d2", MessageType.PROPERTY, "{}"),
                record("2-0", "d2", MessageType.PRESENCE_CONNECTED, "{}")));
        assertThat(out).extracting(RuntimeDecoder.DecodedOrSkip::skip)
                .containsExactly(RuntimeDecoder.SkipReason.TENANT_DISABLED, RuntimeDecoder.SkipReason.TENANT_DISABLED);
        assertThat(skipped("TENANT_DISABLED")).isEqualTo(2.0);
    }

    @Test
    void decodeFailureSkipped() {
        when(decoder.decode(any(), any())).thenThrow(new dev.conduit.server.pipeline.DecodeException(
                dev.conduit.server.pipeline.DeadReason.MALFORMED_JSON, "bad"));
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                record("1-0", "d1", MessageType.PROPERTY, "not json")));
        assertThat(out.get(0).skip()).isEqualTo(RuntimeDecoder.SkipReason.DECODE_FAILED);
        assertThat(skipped("DECODE_FAILED")).isEqualTo(1.0);
    }

    @Test
    void malformedEnvelopeSkipped() {
        MapRecord<String, String, String> broken = StreamRecords.newRecord().in("k").withId(RecordId.of("3-0"))
                .ofMap(Map.of("dk", "d1", "type", "NOPE"));
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(broken));
        assertThat(out.get(0).skip()).isEqualTo(RuntimeDecoder.SkipReason.DECODE_FAILED);
    }

    @Test
    void presencePassesThrough() {
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                record("1-0", "d1", MessageType.PRESENCE_CONNECTED, "{\"connected_at\":1760400000500}"),
                record("2-0", "d1", MessageType.PRESENCE_DISCONNECTED, "{}"),
                record("3-0", "d1", MessageType.COMMAND_REPLY, "{\"id\":\"c-1\"}")));
        assertThat(out).allMatch(d -> d.skip() == null);
        assertThat(out.get(0).event().type()).isEqualTo(MessageType.PRESENCE_CONNECTED);
        assertThat(out.get(0).event().ts()).isEqualTo(1760400000500L);
        assertThat(out.get(0).event().properties()).isEmpty();
        assertThat(out.get(0).event().tenantId()).isEqualTo(7L);
        // 事件时间缺省为平台接收时间
        assertThat(out.get(1).event().ts()).isEqualTo(1760400000123L);
        assertThat(out.get(2).event().type()).isEqualTo(MessageType.COMMAND_REPLY);
        assertThat(out.get(2).event().ts()).isEqualTo(1760400000123L);
    }

    // ---- V0.4-D 经网关的子设备消息 ----

    private static MapRecord<String, String, String> viaGateway(String id, String child, MessageType type) {
        RawMessage m = new RawMessage(null, child, type, "{}".getBytes(StandardCharsets.UTF_8), 1760400000123L,
                Map.of("gateway", "gw", "gatewayProductKey", "gw-pk", "topic", "t"));
        return StreamRecords.newRecord().in("conduit:stream:up:e1:0").withId(RecordId.of(id))
                .ofMap(RawMessageCodec.toFields(m));
    }

    private void gatewaySetup() {
        known.put("gw", new DeviceIdentity(900L, "gw", 7L, "ENABLED", "v", "s", "gw-pk", "ACTIVE", null, null, null,
                null));
        known.put("m1", new DeviceIdentity(1L, "m1", 7L, "ENABLED", "v", "s", "pk", "ACTIVE", null, null, null, 900L));
        known.put("m2", new DeviceIdentity(2L, "m2", 7L, "ENABLED", "v", "s", "pk", "ACTIVE", null, null, null, null));
    }

    @Test
    void boundChildIsDecodedWithProductKeyFromIdentity() {
        gatewaySetup();
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                viaGateway("1-0", "m1", MessageType.PROPERTY),
                viaGateway("2-0", "m1", MessageType.PRESENCE_CONNECTED)));
        assertThat(out).allMatch(d -> d.skip() == null);
        assertThat(out.get(0).event().deviceKey()).isEqualTo("m1");
        assertThat(out.get(0).event().productKey()).isEqualTo("pk");
        assertThat(out.get(0).event().properties()).containsEntry("Ua", 220.5);
        // 网关上下线没有 payload 时间，取平台接收时间
        assertThat(out.get(1).event().ts()).isEqualTo(1760400000123L);
    }

    @Test
    void unboundChildIsSkippedAndCounted() {
        gatewaySetup();
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                viaGateway("1-0", "m2", MessageType.PROPERTY),
                viaGateway("2-0", "ghost", MessageType.PRESENCE_CONNECTED),
                viaGateway("3-0", "m1", MessageType.PROPERTY)));
        assertThat(out).extracting(RuntimeDecoder.DecodedOrSkip::skip).containsExactly(
                RuntimeDecoder.SkipReason.SUB_DEVICE_NOT_BOUND, RuntimeDecoder.SkipReason.SUB_DEVICE_NOT_BOUND, null);
        assertThat(skipped("SUB_DEVICE_NOT_BOUND")).isEqualTo(2.0);
    }

    private static MapRecord<String, String, String> serverDisconnect(String id, String child, String gw,
                                                                      String source) {
        RawMessage m = new RawMessage(null, child, MessageType.PRESENCE_DISCONNECTED, new byte[0], 1760400000123L,
                Map.of("gateway", gw, "source", source));
        return StreamRecords.newRecord().in("conduit:stream:up:e1:0").withId(RecordId.of(id))
                .ofMap(RawMessageCodec.toFields(m));
    }

    @Test
    void boundGatewayLogoutAccepted() {
        gatewaySetup();
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                viaGateway("1-0", "m1", MessageType.PRESENCE_DISCONNECTED)));
        assertThat(out.get(0).skip()).isNull();
        assertThat(out.get(0).event().type()).isEqualTo(MessageType.PRESENCE_DISCONNECTED);
        assertThat(out.get(0).event().via()).isEqualTo("gateway:gw");
    }

    @Test
    void unboundSameTenantLogoutIsSkipped() {
        // m2 与网关同租户但没有绑定到它：规则运行时不接受（入库靠 via 守护放行无害，规则状态没有这层守护）
        gatewaySetup();
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                viaGateway("1-0", "m2", MessageType.PRESENCE_DISCONNECTED)));
        assertThat(out.get(0).skip()).isEqualTo(RuntimeDecoder.SkipReason.SUB_DEVICE_NOT_BOUND);
        assertThat(skipped("SUB_DEVICE_NOT_BOUND")).isEqualTo(1.0);
    }

    @Test
    void cascadeAndUnbindSourcedDisconnectsAccepted() {
        // 解绑后（m2 已无绑定）server 写出的解绑下线、网关已删除后的级联 / 解绑下线都接受
        gatewaySetup();
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                serverDisconnect("1-0", "m2", "gw", "unbind"),
                serverDisconnect("2-0", "m1", "gw", "cascade"),
                serverDisconnect("3-0", "m2", "deleted-gw", "unbind")));
        assertThat(out).allMatch(d -> d.skip() == null);
        assertThat(out.get(0).event().via()).isEqualTo("gateway:gw");
        assertThat(out.get(2).event().via()).isEqualTo("gateway:deleted-gw");
        assertThat(out.get(2).event().productKey()).isEqualTo("pk");
    }

    @Test
    void deletedGatewayLogoutNotFromServerIsSkipped() {
        // 网关身份已不存在（已删除），不是 server 写出的下线：不接受
        gatewaySetup();
        RawMessage forged = new RawMessage(null, "m1", MessageType.PRESENCE_DISCONNECTED, new byte[0], 1760400000123L,
                Map.of("gateway", "deleted-gw", "gatewayProductKey", "gw-pk", "topic", "t"));
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                StreamRecords.newRecord().in("conduit:stream:up:e1:0").withId(RecordId.of("1-0"))
                        .ofMap(RawMessageCodec.toFields(forged)),
                serverDisconnect("2-0", "m1", "deleted-gw", "other")));
        assertThat(out).extracting(RuntimeDecoder.DecodedOrSkip::skip).containsExactly(
                RuntimeDecoder.SkipReason.SUB_DEVICE_NOT_BOUND, RuntimeDecoder.SkipReason.SUB_DEVICE_NOT_BOUND);
    }

    @Test
    void eventsCarryVia() {
        gatewaySetup();
        List<RuntimeDecoder.DecodedOrSkip> out = runtimeDecoder.decode(List.of(
                record("1-0", "d1", MessageType.PROPERTY, "{}"),
                record("2-0", "d1", MessageType.PRESENCE_CONNECTED, "{}"),
                viaGateway("3-0", "m1", MessageType.PROPERTY),
                viaGateway("4-0", "m1", MessageType.PRESENCE_CONNECTED)));
        assertThat(out).extracting(d -> d.event().via())
                .containsExactly("direct", "direct", "gateway:gw", "gateway:gw");
        // outOfOrder 副本保留 via
        assertThat(out.get(2).event().withOutOfOrder(true).via()).isEqualTo("gateway:gw");
    }
}
