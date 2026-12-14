package dev.conduit.server.device.gateway;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.PublishResult;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.tenant.system.GatewayChildrenMapper;
import dev.conduit.server.tenant.system.GatewayChildrenMapper.GatewayChild;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.QueryTimeoutException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 网关掉线级联与解绑下线（V0.4-D spec 7）：按网关取子设备、每台写一条带 gateway / source 属性的下线消息到其所在的流；
 * 写失败的网关返回给调用方（不确认、等重投）；解绑事件尽力而为、不抛出。
 */
class GatewayPresenceCascadeTest {

    private static final long NOW = 1_760_000_000_000L;

    MessageBus bus = mock(MessageBus.class);
    GatewayChildrenMapper mapper = mock(GatewayChildrenMapper.class);
    GatewayPresenceCascade cascade = new GatewayPresenceCascade(bus, mapper,
            Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));

    @SuppressWarnings("unchecked")
    private List<RawMessage> published() {
        ArgumentCaptor<List<RawMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(bus, org.mockito.Mockito.atLeastOnce()).publish(captor.capture());
        List<RawMessage> all = new ArrayList<>();
        captor.getAllValues().forEach(all::addAll);
        return all;
    }

    private static List<PublishResult> ok(int n) {
        List<PublishResult> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            results.add(PublishResult.ok("1-" + i));
        }
        return results;
    }

    @Test
    void publishesOneDisconnectPerChild() {
        when(mapper.findChildren(any())).thenReturn(List.of(
                new GatewayChild("gw", "m1", "meter"), new GatewayChild("gw", "m2", "meter2")));
        when(bus.publish(anyList())).thenAnswer(inv -> ok(inv.<List<?>>getArgument(0).size()));

        Set<String> failed = cascade.cascade(List.of(new GatewayPresenceCascade.Disconnect("gw", 1234L),
                new GatewayPresenceCascade.Disconnect("plain", 99L)));

        assertThat(failed).isEmpty();
        List<RawMessage> messages = published();
        assertThat(messages).hasSize(2);
        assertThat(messages).extracting(RawMessage::deviceKey).containsExactly("m1", "m2");
        assertThat(messages).extracting(RawMessage::productKey).containsExactly("meter", "meter2");
        assertThat(messages).allSatisfy(m -> {
            assertThat(m.type()).isEqualTo(MessageType.PRESENCE_DISCONNECTED);
            assertThat(m.receivedAt()).isEqualTo(1234L);
            assertThat(m.attributes()).isEqualTo(Map.of("gateway", "gw", "source", "cascade"));
            assertThat(m.payload()).isEmpty();
        });
    }

    @Test
    void noChildrenNoPublish() {
        when(mapper.findChildren(any())).thenReturn(List.of());

        assertThat(cascade.cascade(List.of(new GatewayPresenceCascade.Disconnect("d1", 1L)))).isEmpty();

        verify(bus, never()).publish(anyList());
    }

    @Test
    void emptyInputDoesNotQuery() {
        assertThat(cascade.cascade(List.of())).isEmpty();

        verify(mapper, never()).findChildren(any());
    }

    @Test
    void sameGatewayTwiceCascadesEachEvent() {
        when(mapper.findChildren(any())).thenReturn(List.of(new GatewayChild("gw", "m1", "meter")));
        when(bus.publish(anyList())).thenAnswer(inv -> ok(inv.<List<?>>getArgument(0).size()));

        cascade.cascade(List.of(new GatewayPresenceCascade.Disconnect("gw", 1L),
                new GatewayPresenceCascade.Disconnect("gw", 2L)));

        assertThat(published()).extracting(RawMessage::receivedAt).containsExactly(1L, 2L);
    }

    @Test
    void failedPublishReportsGateway() {
        when(mapper.findChildren(any())).thenReturn(List.of(
                new GatewayChild("gwA", "a1", "p"), new GatewayChild("gwB", "b1", "p"),
                new GatewayChild("gwB", "b2", "p")));
        when(bus.publish(anyList())).thenReturn(List.of(PublishResult.ok("1-0"),
                PublishResult.ok("1-1"), PublishResult.failed(new IllegalStateException("XADD failed"))));

        Set<String> failed = cascade.cascade(List.of(new GatewayPresenceCascade.Disconnect("gwA", 1L),
                new GatewayPresenceCascade.Disconnect("gwB", 1L)));

        assertThat(failed).containsExactly("gwB");
    }

    @Test
    void publishThrowingMarksAllFailed() {
        when(mapper.findChildren(any())).thenReturn(List.of(new GatewayChild("gw", "m1", "p")));
        when(bus.publish(anyList())).thenThrow(new IllegalStateException("no connection"));

        assertThat(cascade.cascade(List.of(new GatewayPresenceCascade.Disconnect("gw", 1L)))).containsExactly("gw");
    }

    @Test
    void queryFailurePropagates() {
        when(mapper.findChildren(any())).thenThrow(new QueryTimeoutException("pg down"));

        assertThatThrownBy(() -> cascade.cascade(List.of(new GatewayPresenceCascade.Disconnect("gw", 1L))))
                .isInstanceOf(QueryTimeoutException.class);
    }

    @Test
    void unbindPublishesDisconnectFromOldGateway() {
        when(bus.publish(anyList())).thenAnswer(inv -> ok(inv.<List<?>>getArgument(0).size()));

        cascade.onUnbound(new SubDeviceUnboundEvent(7L, "m1", "gw"));

        List<RawMessage> messages = published();
        assertThat(messages).hasSize(1);
        RawMessage m = messages.getFirst();
        assertThat(m.deviceKey()).isEqualTo("m1");
        assertThat(m.type()).isEqualTo(MessageType.PRESENCE_DISCONNECTED);
        assertThat(m.receivedAt()).isEqualTo(NOW);
        assertThat(m.attributes()).isEqualTo(Map.of("gateway", "gw", "source", "unbind"));
    }

    @Test
    void unbindFailureIsSwallowed() {
        when(bus.publish(anyList())).thenThrow(new IllegalStateException("redis down"));
        assertThatCode(() -> cascade.onUnbound(new SubDeviceUnboundEvent(7L, "m1", "gw"))).doesNotThrowAnyException();

        org.mockito.Mockito.doReturn(List.of(PublishResult.failed(new IllegalStateException("x"))))
                .when(bus).publish(anyList());
        assertThatCode(() -> cascade.onUnbound(new SubDeviceUnboundEvent(7L, "m1", "gw"))).doesNotThrowAnyException();
    }
}
