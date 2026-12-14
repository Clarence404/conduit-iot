package dev.conduit.server.pipeline;

import dev.conduit.common.bus.Delivery;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.PublishResult;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.command.CommandStatusUpdater;
import dev.conduit.server.credential.CredentialAckHandler;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.gateway.GatewayKeyRegistry;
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
import dev.conduit.server.tenant.system.GatewayChildrenMapper;
import dev.conduit.server.thingmodel.ThingModelCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 流水线触发网关掉线级联（V0.4-D spec 7）：直连断开事件经网关 Key 集合（Redis）筛出网关，只对网关级联；普通设备的断开
 * 不查数据库、批末确认。级联不要求断开生效（重投的、网关已重连后才处理到的断开照样级联）。级联写出成功才确认，写失败或查询
 * 暂时失败则不确认（等认领重投），意外错误记日志后照常确认。经绑定校验的网关上线 / 属性把网关 Key 登记进集合。
 */
class GatewayCascadePipelineTest {

    private static final String GROUP = "g";
    private static final String STREAM = "test:up";

    MessageBus bus = mock(MessageBus.class);
    PresenceHandler presenceHandler = mock(PresenceHandler.class);
    DeviceIdentityLookup identities = mock(DeviceIdentityLookup.class);
    GatewayPresenceCascade cascade = mock(GatewayPresenceCascade.class);
    PipelineProperties props = new PipelineProperties(true, GROUP, "c", 100,
            Duration.ofSeconds(1), Duration.ofSeconds(60), Duration.ofSeconds(10), 5, 1);
    PipelineProcessor processor;

    @BeforeEach
    void setUp() {
        processor = processor(cascade);
    }

    private PipelineProcessor processor(GatewayPresenceCascade c) {
        return new PipelineProcessor(bus, props, identities, mock(ThingModelCache.class),
                mock(DecoderRegistry.class), presenceHandler, mock(TelemetryWriter.class), mock(LatestValueStore.class),
                mock(PresenceStore.class), mock(CommandStatusUpdater.class), mock(ShadowUplinkHandler.class),
                mock(CredentialAckHandler.class), mock(OtaProgressHandler.class), mock(OtaInformHandler.class),
                new SimpleMeterRegistry(), Duration.ofMillis(1), Duration.ofMillis(5), c);
    }

    private static Delivery event(String id, String dk, MessageType type, int deliveryCount) {
        RawMessage m = new RawMessage(null, dk, type, "{}".getBytes(StandardCharsets.UTF_8), 100, Map.of());
        return new Delivery(STREAM, id, RawMessageCodec.toFields(m), deliveryCount);
    }

    private static Delivery event(String id, String dk, MessageType type) {
        return event(id, dk, type, 1);
    }

    private static List<Delivery> acked(String... ids) {
        List<String> expected = List.of(ids);
        return argThat(ds -> ds != null && ds.stream().map(Delivery::id).toList().equals(expected));
    }

    @Test
    void gatewayDisconnectCascadesThenAcks() {
        when(presenceHandler.handle(argThat(m -> m != null && m.deviceKey().equals("gw")))).thenReturn(555L);
        when(cascade.gateways(anyCollection())).thenReturn(Set.of("gw"));
        when(cascade.cascade(anyList())).thenReturn(Set.of());

        processor.process(List.of(event("1-0", "gw", MessageType.PRESENCE_DISCONNECTED),
                event("2-0", "d1", MessageType.PRESENCE_DISCONNECTED)));

        verify(cascade).gateways(Set.of("gw", "d1"));
        verify(cascade).cascade(List.of(new Disconnect("gw", 555L)));
        verify(bus).ack(eq(GROUP), acked("2-0"));
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void directDisconnectDoesNotQueryDatabase() {
        // 真实的级联组件：子设备 Mapper（PostgreSQL）与身份查询都不应被碰到，只问一次 Redis 网关 Key 集合
        GatewayChildrenMapper mapper = mock(GatewayChildrenMapper.class);
        GatewayKeyRegistry registry = mock(GatewayKeyRegistry.class);
        when(registry.members(anyCollection())).thenReturn(Set.of());
        PipelineProcessor p = processor(new GatewayPresenceCascade(bus, mapper, registry, Clock.systemUTC()));

        // （上线事件另有影子补发的身份查询，属既有行为，这里只看断开）
        p.process(List.of(event("1-0", "d1", MessageType.PRESENCE_DISCONNECTED),
                event("2-0", "d2", MessageType.PRESENCE_DISCONNECTED)));

        verify(registry).members(Set.of("d1", "d2"));
        verifyNoInteractions(mapper);
        verifyNoInteractions(identities);
        verify(bus, never()).publish(anyList());
        verify(bus).ack(eq(GROUP), acked("1-0", "2-0"));
    }

    @Test
    void redeliveredNonAppliedDisconnectStillCascades() {
        // 断开没有写入在线状态（网关已重连、上线事件更晚）也照样级联：重新 login 的子设备由 since 拒绝，没有的随之离线
        GatewayChildrenMapper mapper = mock(GatewayChildrenMapper.class);
        GatewayKeyRegistry registry = mock(GatewayKeyRegistry.class);
        when(registry.members(anyCollection())).thenReturn(Set.of("gw"));
        when(mapper.findChildren(anyCollection())).thenReturn(List.of(
                new GatewayChildrenMapper.GatewayChild("gw", "m1", "meter")));
        when(bus.publish(anyList())).thenReturn(List.of(PublishResult.ok("9-0")));
        when(presenceHandler.handle(any())).thenReturn(1000L);
        PipelineProcessor p = processor(new GatewayPresenceCascade(bus, mapper, registry, Clock.systemUTC()));

        p.process(List.of(event("1-0", "gw", MessageType.PRESENCE_DISCONNECTED, 2)));

        verify(bus).publish(argThat((List<RawMessage> ms) -> ms != null && ms.size() == 1
                && ms.getFirst().deviceKey().equals("m1") && ms.getFirst().receivedAt() == 1000L
                && "cascade".equals(ms.getFirst().attributes().get("source"))));
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void connectDoesNotCascade() {
        processor.process(List.of(event("1-0", "gw", MessageType.PRESENCE_CONNECTED)));

        verify(cascade, never()).gateways(anyCollection());
        verify(cascade, never()).cascade(anyList());
        verify(bus).ack(eq(GROUP), acked("1-0"));
    }

    @Test
    void failedGatewayIsLeftUnacked() {
        when(cascade.gateways(anyCollection())).thenReturn(Set.of("gwA", "gwB"));
        when(cascade.cascade(anyList())).thenReturn(Set.of("gwB"));

        processor.process(List.of(event("1-0", "gwA", MessageType.PRESENCE_DISCONNECTED),
                event("2-0", "gwB", MessageType.PRESENCE_DISCONNECTED)));

        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).ack(eq(GROUP), acked("2-0"));
        verify(bus, never()).ack(eq(GROUP), acked("1-0", "2-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void recoverableQueryFailureLeavesGatewayDisconnectsUnacked() {
        when(cascade.gateways(anyCollection())).thenReturn(Set.of("gw"));
        when(cascade.cascade(anyList())).thenThrow(new QueryTimeoutException("pg down"));

        processor.process(List.of(event("1-0", "gw", MessageType.PRESENCE_DISCONNECTED),
                event("2-0", "d1", MessageType.PRESENCE_DISCONNECTED)));

        // 普通设备的断开不受数据库故障影响
        verify(bus).ack(eq(GROUP), acked("2-0"));
        verify(bus, never()).ack(eq(GROUP), acked("1-0"));
        verify(bus, never()).recordDead(any(), anyString(), anyMap());
    }

    @Test
    void registryUnavailableBacksOffInPlace() {
        AtomicInteger failures = new AtomicInteger(2);
        when(cascade.gateways(anyCollection())).thenAnswer(inv -> {
            if (failures.getAndDecrement() > 0) {
                throw new RedisConnectionFailureException("redis down");
            }
            return Set.of();
        });

        processor.process(List.of(event("1-0", "d1", MessageType.PRESENCE_DISCONNECTED)));

        verify(bus).ack(eq(GROUP), acked("1-0"));
        verify(cascade, never()).cascade(anyList());
    }

    @Test
    void unexpectedFailureIsLoggedAndAcked() {
        when(cascade.gateways(anyCollection())).thenReturn(Set.of("gw"));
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
        verify(cascade, never()).registerGateways(anyCollection());
    }

    @Test
    void verifiedGatewayLoginRegistersGateway() {
        when(identities.findAll(any())).thenReturn(Map.of(
                "gw", new DeviceIdentity(900L, "gw", 7L, "ENABLED", "v", "s", "gw-pk", "ACTIVE", null, null, null, null),
                "m1", new DeviceIdentity(1L, "m1", 7L, "ENABLED", "v", "s", "meter", "ACTIVE", null, null, null, 900L),
                "m2", new DeviceIdentity(2L, "m2", 7L, "ENABLED", "v", "s", "meter", "ACTIVE", null, null, null, null)));
        RawMessage ok = new RawMessage(null, "m1", MessageType.PRESENCE_CONNECTED, new byte[0], 100,
                Map.of("gateway", "gw"));
        RawMessage unbound = new RawMessage(null, "m2", MessageType.PRESENCE_CONNECTED, new byte[0], 100,
                Map.of("gateway", "gw2"));

        processor.process(List.of(new Delivery(STREAM, "1-0", RawMessageCodec.toFields(ok), 1),
                new Delivery(STREAM, "2-0", RawMessageCodec.toFields(unbound), 1)));

        verify(cascade).registerGateways(Set.of("gw"));
    }
}
