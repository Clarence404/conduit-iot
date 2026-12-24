package dev.conduit.server.webhook;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.AlarmEffectKeyMapper;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.rules.runtime.SideEffect;
import dev.conduit.server.webhook.PresencePushProcessor.State;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 上下线推送处理器：只在状态变化时写一条，来源与先后规则同离线告警，重放不重复。 */
class PresencePushProcessorTest {

    private static final long T0 = 1_800_000_000_000L;
    private static final String GW = "gateway:gw1";

    private final PresenceSubscriptions subscriptions = mock(PresenceSubscriptions.class);
    private final List<String> written = new ArrayList<>();
    private final Set<String> keys = new HashSet<>();
    private PresencePushProcessor p;
    private State state;

    private final Effects fx = new Effects() {
        @Override
        public void schedule(String deviceKey, String instanceKey, long fireAt) {
            throw new AssertionError("不应登记定时器");
        }

        @Override
        public void cancelTimers(String deviceKey, String instanceKey) {
        }

        @Override
        public void sideEffect(String effectKey, SideEffect action) {
            action.apply();
        }
    };

    @BeforeEach
    void setUp() {
        AlarmEffectKeyMapper effectKeys = mock(AlarmEffectKeyMapper.class);
        when(effectKeys.insertIfAbsent(anyString(), anyLong())).thenAnswer(i -> keys.add(i.getArgument(0)) ? 1 : 0);
        WebhookDeliveryMapper deliveries = mock(WebhookDeliveryMapper.class);
        when(deliveries.enqueuePresence(anyLong(), anyString(), anyString(), any())).thenAnswer(i -> {
            written.add(i.getArgument(2) + "@" + (((OffsetDateTime) i.getArgument(3)).toInstant().toEpochMilli() - T0));
            return 1;
        });
        when(subscriptions.wants(7)).thenReturn(true);
        p = new PresencePushProcessor(subscriptions, effectKeys, deliveries);
    }

    private void on(MessageType type, long at, String via) {
        state = p.onMessage(new DeviceEvent("1-0", 7, "pk", "dk", type, T0 + at, T0 + at, Map.of(), false, via), "t", state, fx);
        if (state != null) {
            State copy = p.decode(p.encode(state));
            assertThat(copy).isEqualTo(state);
        }
    }

    private void up(long at) {
        on(MessageType.PRESENCE_CONNECTED, at, "direct");
    }

    private void down(long at) {
        on(MessageType.PRESENCE_DISCONNECTED, at, "direct");
    }

    @Test
    void onlyChangesArePushed() {
        up(0);
        up(5);
        down(10);
        down(12);
        up(20);
        assertThat(written).containsExactly("device.online@0", "device.offline@10", "device.online@20");
    }

    @Test
    void dataEstablishesStateAndRevives() {
        on(MessageType.PROPERTY, 0, "direct");
        assertThat(written).isEmpty();
        down(1000);
        on(MessageType.PROPERTY, 11_000, "direct");
        assertThat(written).as("10 秒宽限内的数据不算上线").containsExactly("device.offline@1000");
        on(MessageType.PROPERTY, 11_001, "direct");
        assertThat(written).containsExactly("device.offline@1000", "device.online@11001");
    }

    @Test
    void staleAndForeignOfflineIgnored() {
        up(100);
        down(50);
        on(MessageType.PRESENCE_DISCONNECTED, 200, GW);
        assertThat(written).containsExactly("device.online@100");
        on(MessageType.PRESENCE_CONNECTED, 300, GW);
        down(400);
        assertThat(written).as("改经网关后，迟到的直连断开不算").hasSize(1);
        on(MessageType.PRESENCE_DISCONNECTED, 500, GW);
        assertThat(written).containsExactly("device.online@100", "device.offline@500");
    }

    @Test
    void firstSeenOffline() {
        on(MessageType.PRESENCE_DISCONNECTED, 0, GW);
        assertThat(state).isNull();
        assertThat(written).isEmpty();
        down(10);
        assertThat(written).containsExactly("device.offline@10");
    }

    @Test
    void replayDoesNotDuplicate() {
        up(0);
        down(10);
        state = null;
        up(0);
        down(10);
        assertThat(written).hasSize(2);
    }

    @Test
    void unsubscribedTenantIsSkipped() {
        DeviceEvent e = new DeviceEvent("1-0", 8, "pk", "dk", MessageType.PRESENCE_CONNECTED, T0, T0, Map.of(), false, "direct");
        assertThat(p.instanceKeys(e)).isEmpty();
        assertThatThrownBy(() -> p.decode(new byte[]{9})).isInstanceOf(IllegalArgumentException.class);
    }
}
