package dev.conduit.server.webhook;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.AlarmEffectKeyMapper;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.DeviceTimer;
import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.rules.runtime.KeyedProcessor;
import dev.conduit.server.tenant.TenantContext;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;

/**
 * 设备上下线事件的推送（V0.7-B spec 第 5 节），运行在规则运行时里，不占用入库流水线。状态变化时写待发记录，同一变化只写一次。
 * <p>来源规则同离线告警：在线时来源不同的下线忽略（网关掉线不影响自己直连在线的子设备）；没有状态时忽略网关来源的下线。
 * 数据只在「已离线」时作为上线证据，且两个时钟都须晚于下线 10 秒；第一次见到设备是数据时只记状态、不推送。
 */
@Component
public class PresencePushProcessor implements KeyedProcessor<PresencePushProcessor.State> {

    public static final String ID = "push.presence";
    private static final byte FORMAT = 1;
    private static final long DATA_GRACE_MS = 10_000L;
    private static final Set<String> KEYS = Set.of("t");

    /**
     * 设备的上下线状态。
     *
     * @param since 当前状态的起点；由数据得知在线、起点不明时为 {@link Long#MIN_VALUE}
     */
    public record State(boolean online, long since, String via) {
    }

    private final PresenceSubscriptions subscriptions;
    private final AlarmEffectKeyMapper keys;
    private final WebhookDeliveryMapper deliveries;

    public PresencePushProcessor(PresenceSubscriptions subscriptions, AlarmEffectKeyMapper keys,
                                 WebhookDeliveryMapper deliveries) {
        this.subscriptions = subscriptions;
        this.keys = keys;
        this.deliveries = deliveries;
    }

    @Override
    public String id() {
        return ID;
    }

    /** 租户没有勾选上下线时为空：不处理，已有状态由运行时丢弃。 */
    @Override
    public Set<String> instanceKeys(DeviceEvent e) {
        return subscriptions.wants(e.tenantId()) ? KEYS : Set.of();
    }

    @Override
    public State onMessage(DeviceEvent e, String instanceKey, State s, Effects fx) {
        if (e.type() == MessageType.PROPERTY) {
            if (s == null) {
                return new State(true, Long.MIN_VALUE, e.via());
            }
            if (s.online() || e.ts() <= s.since() + DATA_GRACE_MS || e.receivedAt() <= s.since() + DATA_GRACE_MS) {
                return s;
            }
            return change(e, true, e.receivedAt(), fx);
        }
        boolean up = e.type() == MessageType.PRESENCE_CONNECTED;
        if (!up && e.type() != MessageType.PRESENCE_DISCONNECTED) {
            return s;
        }
        if (s == null) {
            return !up && !PresenceStore.VIA_DIRECT.equals(e.via()) ? null : change(e, up, e.ts(), fx);
        }
        if (e.ts() < s.since() || (!up && s.online() && !s.via().equals(e.via()))) {
            return s;
        }
        if (up == s.online()) {
            // 状态没变：上线事件改来源（如由经网关改为直连），并记下更晚的起点供之后比较先后
            return up ? new State(true, e.ts(), e.via()) : s;
        }
        return change(e, up, e.ts(), fx);
    }

    private State change(DeviceEvent e, boolean online, long at, Effects fx) {
        String event = online ? "device.online" : "device.offline";
        String key = "push:" + e.deviceKey() + ":" + event + ":" + at;
        TenantContext.runAs(e.tenantId(), () -> fx.sideEffect(key, () -> {
            if (keys.insertIfAbsent(key, e.tenantId()) == 1) {
                deliveries.enqueuePresence(e.tenantId(), e.deviceKey(), event,
                        OffsetDateTime.ofInstant(Instant.ofEpochMilli(at), ZoneOffset.UTC));
            }
        }));
        return new State(online, at, e.via());
    }

    /** 不登记定时器。 */
    @Override
    public State onTimer(DeviceTimer t, String instanceKey, State state, Effects fx) {
        return state;
    }

    @Override
    public byte[] encode(State s) {
        byte[] via = s.via().getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(10 + via.length).put(FORMAT).put((byte) (s.online() ? 1 : 0)).putLong(s.since())
                .put(via).array();
    }

    @Override
    public State decode(byte[] bytes) {
        if (bytes == null || bytes.length < 10 || bytes[0] != FORMAT) {
            throw new IllegalArgumentException("未知的上下线推送状态格式");
        }
        ByteBuffer b = ByteBuffer.wrap(bytes, 1, bytes.length - 1);
        boolean online = b.get() == 1;
        long since = b.getLong();
        byte[] via = new byte[b.remaining()];
        b.get(via);
        return new State(online, since, new String(via, StandardCharsets.UTF_8));
    }
}
