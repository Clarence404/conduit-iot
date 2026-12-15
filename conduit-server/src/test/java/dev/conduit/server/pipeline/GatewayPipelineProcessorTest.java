package dev.conduit.server.pipeline;

import dev.conduit.common.bus.Delivery;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.command.CommandReplyParser;
import dev.conduit.server.command.CommandStatusUpdater;
import dev.conduit.server.credential.CredentialAckHandler;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.gateway.DownlinkRoute;
import dev.conduit.server.ota.OtaInformHandler;
import dev.conduit.server.ota.OtaProgressHandler;
import dev.conduit.server.pipeline.codec.DecodeContext;
import dev.conduit.server.pipeline.codec.DecodedPayload;
import dev.conduit.server.pipeline.codec.DecoderRegistry;
import dev.conduit.server.pipeline.codec.PayloadDecoder;
import dev.conduit.server.presence.PresenceHandler;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.shadow.ShadowMessage;
import dev.conduit.server.shadow.ShadowUplinkHandler;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.telemetry.TelemetryPoint;
import dev.conduit.server.telemetry.TelemetryWriter;
import dev.conduit.server.telemetry.WriteResult;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.ThingModelCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 流水线处理经网关拆分的子设备消息（V0.4-D spec 6.3 / 7）：逐条绑定校验、productKey 取子设备身份、
 * 数据来源 {@code gateway:{gwDk}}、上下线经网关、下线豁免绑定校验、回执经网关；直连消息行为不变。
 */
class GatewayPipelineProcessorTest {

    private static final String GROUP = "g";
    private static final String STREAM = "test:up";
    private static final long GW_ID = 900L;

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
    PipelineProcessor processor;
    final Map<String, DeviceIdentity> known = new HashMap<>();
    final AtomicInteger lookupFailures = new AtomicInteger();

    @BeforeEach
    void setUp() {
        PipelineProperties props = new PipelineProperties(true, GROUP, "c", 100,
                Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofSeconds(10), 5, 1);
        processor = new PipelineProcessor(bus, props, identities, thingModels, decoders, presenceHandler, writer,
                latest, presence, commands, shadows, mock(CredentialAckHandler.class), mock(OtaProgressHandler.class),
                mock(OtaInformHandler.class), meters, Duration.ofMillis(1), Duration.ofMillis(5));
        when(thingModels.find(anyString())).thenReturn(Optional.of(new ProductProfile("standard-json", Map.of())));
        when(decoders.find("standard-json")).thenReturn(Optional.of(decoder));
        when(decoder.decode(any(), any())).thenReturn(new DecodedPayload(1L, Map.of("Ua", 1.0)));
        when(writer.write(anyList())).thenReturn(WriteResult.ok());
        when(identities.findAll(any())).thenAnswer(inv -> {
            if (lookupFailures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new RedisConnectionFailureException("down");
            }
            Map<String, DeviceIdentity> found = new HashMap<>();
            for (String dk : inv.<java.util.Collection<String>>getArgument(0)) {
                DeviceIdentity id = known.get(dk);
                if (id != null) {
                    found.put(dk, id);
                }
            }
            return found;
        });
        known.put("gw", device(GW_ID, "gw", "gw-pk", "ENABLED", null));
        known.put("m1", device(1L, "m1", "meter-pk", "ENABLED", GW_ID));
        known.put("m2", device(2L, "m2", "meter-pk", "ENABLED", null));
        known.put("d1", device(3L, "d1", "pk", "ENABLED", null));
    }

    private static DeviceIdentity device(long id, String dk, String pk, String status, Long gatewayId) {
        return new DeviceIdentity(id, dk, 7L, status, "v", "s", pk, "ACTIVE", null, null, null, gatewayId);
    }

    private static Delivery viaGateway(String id, String child, MessageType type, String payload, long receivedAt) {
        RawMessage m = new RawMessage(null, child, type, payload.getBytes(StandardCharsets.UTF_8), receivedAt,
                Map.of("gateway", "gw", "gatewayProductKey", "gw-pk", "topic", "conduit/gw-pk/gw/up/sub/x"));
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    private static Delivery direct(String id, String dk, long receivedAt) {
        RawMessage m = new RawMessage("pk", dk, MessageType.PROPERTY, "{}".getBytes(StandardCharsets.UTF_8),
                receivedAt, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    private static List<Delivery> acked(String... ids) {
        List<String> expected = List.of(ids);
        return argThat(ds -> ds != null && ds.stream().map(Delivery::id).toList().equals(expected));
    }

    private void verifyDead(String id, String reason) {
        verify(bus).recordDead(argThat(d -> d != null && d.id().equals(id)), eq(reason), anyMap());
    }

    @Test
    void boundChildPropertyIsIngestedUnderChildWithGatewayVia() {
        processor.process(List.of(viaGateway("1-0", "m1", MessageType.PROPERTY, "{}", 100)));

        ArgumentCaptor<DecodeContext> ctx = ArgumentCaptor.forClass(DecodeContext.class);
        verify(decoder).decode(ctx.capture(), any());
        assertThat(ctx.getValue().productKey()).isEqualTo("meter-pk");
        assertThat(ctx.getValue().deviceKey()).isEqualTo("m1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TelemetryPoint>> points = ArgumentCaptor.forClass(List.class);
        verify(writer).write(points.capture());
        assertThat(points.getValue()).singleElement()
                .satisfies(p -> {
                    assertThat(p.deviceKey()).isEqualTo("m1");
                    assertThat(p.productKey()).isEqualTo("meter-pk");
                    assertThat(p.tenantId()).isEqualTo(7L);
                });
        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(presence).applyDataBatch(Map.of("m1", new PresenceStore.DataSeen(100L, PresenceStore.viaGateway("gw"))));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void mixedBatchOnlyUnboundIsDeadLettered() {
        processor.process(List.of(
                viaGateway("1-0", "m1", MessageType.PROPERTY, "{}", 100),
                viaGateway("2-0", "m2", MessageType.PROPERTY, "{}", 100),
                viaGateway("3-0", "ghost", MessageType.PROPERTY, "{}", 100),
                direct("4-0", "d1", 100)));

        verifyDead("2-0", "SUB_DEVICE_NOT_BOUND");
        verifyDead("3-0", "SUB_DEVICE_NOT_BOUND");
        verify(bus).ack(eq(GROUP), acked("1-0", "4-0"));
        verify(presence).applyDataBatch(Map.of(
                "m1", new PresenceStore.DataSeen(100L, PresenceStore.viaGateway("gw")),
                "d1", new PresenceStore.DataSeen(100L, PresenceStore.VIA_DIRECT)));
        assertThat(meters.find("conduit.pipeline.dead").tag("reason", "SUB_DEVICE_NOT_BOUND").counter().count())
                .isEqualTo(2.0);
    }

    @Test
    void identitiesOfChildrenAndGatewayAreLookedUpInOneBatch() {
        processor.process(List.of(
                viaGateway("1-0", "m1", MessageType.PROPERTY, "{}", 100),
                viaGateway("2-0", "m1", MessageType.PRESENCE_CONNECTED, "", 100),
                direct("3-0", "d1", 100)));

        verify(identities).findAll(argThat(keys -> keys.containsAll(List.of("m1", "gw", "d1"))));
    }

    @Test
    void disabledGatewayRejectsAll() {
        known.put("gw", device(GW_ID, "gw", "gw-pk", "DISABLED", null));

        processor.process(List.of(
                viaGateway("1-0", "m1", MessageType.PROPERTY, "{}", 100),
                viaGateway("2-0", "m1", MessageType.PRESENCE_CONNECTED, "", 100)));

        verifyDead("1-0", "SUB_DEVICE_NOT_BOUND");
        verifyDead("2-0", "SUB_DEVICE_NOT_BOUND");
        verify(writer, never()).write(anyList());
        verify(presenceHandler, never()).handleGateway(any(), anyString());
    }

    @Test
    void disabledChildIsDeviceDisabled() {
        known.put("m1", device(1L, "m1", "meter-pk", "DISABLED", GW_ID));

        processor.process(List.of(
                viaGateway("1-0", "m1", MessageType.PROPERTY, "{}", 100),
                viaGateway("2-0", "m1", MessageType.PRESENCE_CONNECTED, "", 100)));

        verifyDead("1-0", "DEVICE_DISABLED");
        verifyDead("2-0", "DEVICE_DISABLED");
    }

    @Test
    void gatewayLoginAppliesPresenceViaGatewayAndTriggersShadow() {
        processor.process(List.of(viaGateway("1-0", "m1", MessageType.PRESENCE_CONNECTED, "", 100)));

        InOrder order = inOrder(presenceHandler, bus, shadows);
        order.verify(presenceHandler).handleGateway(argThat(m -> m.deviceKey().equals("m1")), eq("gw"));
        order.verify(bus).ack(eq(GROUP), acked("1-0"));
        order.verify(shadows).onConnected(7L, Map.of("m1", "meter-pk"));
        verify(presenceHandler, never()).handle(any());
    }

    @Test
    void unboundLoginIsDeadLettered() {
        processor.process(List.of(viaGateway("1-0", "m2", MessageType.PRESENCE_CONNECTED, "", 100)));

        verifyDead("1-0", "SUB_DEVICE_NOT_BOUND");
        verify(presenceHandler, never()).handleGateway(any(), anyString());
        verify(shadows, never()).onConnected(anyLong(), anyMap());
    }

    @Test
    void logoutFromOldGatewayIsAcceptedAfterUnbind() {
        processor.process(List.of(viaGateway("1-0", "m2", MessageType.PRESENCE_DISCONNECTED, "", 100)));

        verify(presenceHandler).handleGateway(argThat(m -> m.deviceKey().equals("m2")), eq("gw"));
        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void presenceLookupOutageIsRetriedNotDeadLettered() {
        lookupFailures.set(2);

        processor.process(List.of(viaGateway("1-0", "m1", MessageType.PRESENCE_CONNECTED, "", 100)));

        verify(presenceHandler).handleGateway(any(), eq("gw"));
        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void directPresenceIsUnchanged() {
        RawMessage m = new RawMessage(null, "d1", MessageType.PRESENCE_CONNECTED,
                "{\"connected_at\":5}".getBytes(StandardCharsets.UTF_8), 100, Map.of());
        processor.process(List.of(new Delivery(STREAM, "1-0", RawMessageCodec.toFields(m), 1)));

        verify(presenceHandler).handle(any());
        verify(presenceHandler, never()).handleGateway(any(), anyString());
    }

    @Test
    void gatewayReplyIsCheckedAndAppliedToChild() {
        when(commands.applyReply(anyLong(), anyString(), any())).thenReturn(true);

        processor.process(List.of(
                viaGateway("1-0", "m1", MessageType.COMMAND_REPLY, "{\"id\":\"c-1\",\"code\":0}", 100),
                viaGateway("2-0", "m2", MessageType.COMMAND_REPLY, "{\"id\":\"c-2\",\"code\":0}", 100)));

        verify(commands).applyReply(7L, "m1", new CommandReplyParser.Reply("c-1", 0, null, null));
        verify(commands, never()).applyReply(anyLong(), eq("m2"), any());
        verifyDead("2-0", "SUB_DEVICE_NOT_BOUND");
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void unboundShadowIsDeadLettered() {
        processor.process(List.of(viaGateway("1-0", "m2", MessageType.SHADOW, "{\"method\":\"get\"}", 100)));

        verifyDead("1-0", "SUB_DEVICE_NOT_BOUND");
        verify(shadows, never()).handle(anyLong(), anyString(), anyString(), any(), any());
    }

    @Test
    void shadowGetViaGatewayRepliesViaGateway() {
        processor.process(List.of(viaGateway("1-0", "m1", MessageType.SHADOW, "{\"method\":\"get\"}", 100)));

        // get 按来源回复：经网关来的经该网关（productKey 取网关可信身份），身份与 productKey 取子设备
        verify(shadows).handle(7L, "meter-pk", "m1", new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null),
                DownlinkRoute.viaGateway("gw-pk", "gw"));
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void directShadowGetRepliesDirect() {
        RawMessage m = new RawMessage("pk", "d1", MessageType.SHADOW,
                "{\"method\":\"get\"}".getBytes(StandardCharsets.UTF_8), 100, Map.of());
        processor.process(List.of(new Delivery(STREAM, "1-0", RawMessageCodec.toFields(m), 1)));

        verify(shadows).handle(7L, "pk", "d1", new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null),
                DownlinkRoute.DIRECT);
    }

    @Test
    void latestDataSourceWinsWhenOneDeviceAppearsViaTwoSources() {
        // m1 本批先直连（ts 300）后经网关（ts 100）：取 receivedAt 最大者的来源
        RawMessage m = new RawMessage("meter-pk", "m1", MessageType.PROPERTY, "{}".getBytes(StandardCharsets.UTF_8),
                300, Map.of());
        processor.process(List.of(
                new Delivery(STREAM, "1-0", RawMessageCodec.toFields(m), 1),
                viaGateway("2-0", "m1", MessageType.PROPERTY, "{}", 100)));
        verify(presence).applyDataBatch(Map.of("m1", new PresenceStore.DataSeen(300L, PresenceStore.VIA_DIRECT)));
    }

    @Test
    void tieOnReceivedAtTakesLastInBatchOrder() {
        // 直连消息的 productKey 与 m1 身份不一致会被 PRODUCT_MISMATCH 拒收，这里用身份的 productKey
        RawMessage m = new RawMessage("meter-pk", "m1", MessageType.PROPERTY, "{}".getBytes(StandardCharsets.UTF_8),
                200, Map.of());
        processor.process(List.of(
                new Delivery(STREAM, "1-0", RawMessageCodec.toFields(m), 1),
                viaGateway("2-0", "m1", MessageType.PROPERTY, "{}", 200)));
        verify(presence).applyDataBatch(Map.of("m1", new PresenceStore.DataSeen(200L, PresenceStore.viaGateway("gw"))));
    }
}
