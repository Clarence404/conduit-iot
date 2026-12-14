package dev.conduit.server.pipeline;

import dev.conduit.common.bus.Delivery;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.command.CommandStatusUpdater;
import dev.conduit.server.credential.CredentialAckHandler;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.gateway.GatewayPresenceCascade;
import dev.conduit.server.device.gateway.GatewayPresenceCascade.Disconnect;
import dev.conduit.server.ota.OtaInformHandler;
import dev.conduit.server.ota.OtaProgressHandler;
import dev.conduit.server.pipeline.codec.DecoderRegistry;
import dev.conduit.server.presence.PresenceHandler;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.shadow.ShadowUplinkHandler;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.telemetry.TelemetryWriter;
import dev.conduit.server.thingmodel.ThingModelCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 流水线触发网关掉线级联（V0.4-D spec 7）：直连下线事件真正生效时把（设备 Key，事件时间）交给级联；
 * 级联写出成功才确认该断开事件，写失败或查询暂时失败则不确认（等认领重投、重新级联），意外错误记日志后照常确认。
 */
class GatewayCascadePipelineTest {

    private static final String GROUP = "g";
    private static final String STREAM = "test:up";

    MessageBus bus = mock(MessageBus.class);
    PresenceHandler presenceHandler = mock(PresenceHandler.class);
    GatewayPresenceCascade cascade = mock(GatewayPresenceCascade.class);
    PipelineProcessor processor;

    @BeforeEach
    void setUp() {
        PipelineProperties props = new PipelineProperties(true, GROUP, "c", 100,
                Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofSeconds(10), 5, 1);
        processor = new PipelineProcessor(bus, props, mock(DeviceIdentityLookup.class), mock(ThingModelCache.class),
                mock(DecoderRegistry.class), presenceHandler, mock(TelemetryWriter.class), mock(LatestValueStore.class),
                mock(PresenceStore.class), mock(CommandStatusUpdater.class), mock(ShadowUplinkHandler.class),
                mock(CredentialAckHandler.class), mock(OtaProgressHandler.class), mock(OtaInformHandler.class),
                new SimpleMeterRegistry(), Duration.ofMillis(1), Duration.ofMillis(5), cascade);
    }

    private static Delivery event(String id, String dk, MessageType type) {
        RawMessage m = new RawMessage(null, dk, type, "{}".getBytes(StandardCharsets.UTF_8), 100, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), 1);
    }

    private static List<Delivery> acked(String... ids) {
        List<String> expected = List.of(ids);
        return argThat(ds -> ds != null && ds.stream().map(Delivery::id).toList().equals(expected));
    }

    @Test
    void appliedDisconnectCascadesThenAcks() {
        when(presenceHandler.handle(argThat(m -> m != null && m.deviceKey().equals("gw")))).thenReturn(OptionalLong.of(555L));
        when(cascade.cascade(anyList())).thenReturn(Set.of());

        processor.process(List.of(event("1-0", "gw", MessageType.PRESENCE_DISCONNECTED),
                event("2-0", "d1", MessageType.PRESENCE_CONNECTED)));

        verify(cascade).cascade(List.of(new Disconnect("gw", 555L)));
        verify(bus).ack(eq(GROUP), acked("2-0"));
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void ignoredDisconnectDoesNotCascade() {
        when(presenceHandler.handle(any())).thenReturn(OptionalLong.empty());

        processor.process(List.of(event("1-0", "gw", MessageType.PRESENCE_DISCONNECTED)));

        verify(cascade, never()).cascade(anyList());
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void connectDoesNotCascade() {
        when(presenceHandler.handle(any())).thenReturn(OptionalLong.of(1L));

        processor.process(List.of(event("1-0", "gw", MessageType.PRESENCE_CONNECTED)));

        verify(cascade, never()).cascade(anyList());
    }

    @Test
    void failedGatewayIsLeftUnacked() {
        when(presenceHandler.handle(any())).thenReturn(OptionalLong.of(1L));
        when(cascade.cascade(anyList())).thenReturn(Set.of("gwB"));

        processor.process(List.of(event("1-0", "gwA", MessageType.PRESENCE_DISCONNECTED),
                event("2-0", "gwB", MessageType.PRESENCE_DISCONNECTED)));

        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).ack(eq(GROUP), acked("2-0"));
        verify(bus, never()).ack(eq(GROUP), acked("1-0", "2-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void recoverableQueryFailureLeavesAllUnacked() {
        when(presenceHandler.handle(any())).thenReturn(OptionalLong.of(1L));
        when(cascade.cascade(anyList())).thenThrow(new QueryTimeoutException("pg down"));

        processor.process(List.of(event("1-0", "gw", MessageType.PRESENCE_DISCONNECTED)));

        verify(bus, never()).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void unexpectedFailureIsLoggedAndAcked() {
        when(presenceHandler.handle(any())).thenReturn(OptionalLong.of(1L));
        when(cascade.cascade(anyList())).thenThrow(new IllegalStateException("bug"));

        processor.process(List.of(event("1-0", "gw", MessageType.PRESENCE_DISCONNECTED)));

        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void gatewaySourcedDisconnectDoesNotCascade() {
        RawMessage m = new RawMessage(null, "m1", MessageType.PRESENCE_DISCONNECTED, new byte[0], 100,
                Map.of("gateway", "gw"));
        processor.process(List.of(new Delivery(STREAM, "1-0", RawMessageCodec.toFields(m), 1)));

        verify(cascade, never()).cascade(anyList());
    }
}
