package dev.conduit.server.alarm.processor;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.AlarmEffects;
import dev.conduit.server.alarm.AlarmRule;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.RuleParams.OfflineParams;
import dev.conduit.server.alarm.RuleType;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.DeviceTimer;
import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.rules.runtime.KeyedProcessor;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 离线超时处理器 {@code rule.offline}（V0.5-B spec 3.3）：只依据 EMQX 上下线事件，不依据「一段时间没数据」。
 * <ul>
 *   <li>下线事件：离线起点 = 事件 ts，登记定时器 {@code fireAt = 起点 + N 分钟}。</li>
 *   <li>上线事件（ts ≥ 起点）：取消定时器；告警开着则恢复，恢复时刻 = 上线事件 ts。</li>
 *   <li>定时器到期：仍为离线则开告警，告警时刻 = fireAt。</li>
 *   <li>数据消息不改变在线状态；乱序消息、早于离线起点的上线事件都忽略。</li>
 * </ul>
 * 定时器回调没有经过 {@code instanceKeys} / {@code onConfigChanged}，因此回调里自己复核规则
 * （缺失、停用、版本与状态所依据的不一致都不开告警、丢弃状态）。规则创建前已离线的设备不回溯。
 */
@Component
public class OfflineProcessor implements KeyedProcessor<OfflineState> {

    /** 处理器 id。 */
    public static final String ID = "rule.offline";
    private static final long MINUTE = 60_000L;

    private final RuleProcessorSupport support;
    private final AlarmEffects alarms;

    public OfflineProcessor(RuleProcessorSupport support, AlarmEffects alarms) {
        this.support = support;
        this.alarms = alarms;
    }

    @Override
    public String id() {
        return ID;
    }

    /** 该设备适用的离线规则 id；失败抛出（见 {@link RuleProcessorSupport#instanceKeys}）。 */
    @Override
    public Set<String> instanceKeys(DeviceEvent e) {
        return support.instanceKeys(e, RuleType.OFFLINE);
    }

    @Override
    public long configVersion(String instanceKey) {
        return support.configVersion(instanceKey);
    }

    /**
     * 处理上下线事件，其他类型的消息原样返回状态。规则暂时取不到时保持原状态；设备已不存在时丢弃状态。
     */
    @Override
    public OfflineState onMessage(DeviceEvent e, String instanceKey, OfflineState state, Effects fx) {
        boolean down = e.type() == MessageType.PRESENCE_DISCONNECTED;
        if ((!down && e.type() != MessageType.PRESENCE_CONNECTED) || e.outOfOrder()) {
            return state;
        }
        AlarmRule rule = support.rule(e.tenantId(), instanceKey).orElse(null);
        if (rule == null || !(rule.params() instanceof OfflineParams p)) {
            return state;
        }
        OfflineState s = state == null ? OfflineState.online(e.tenantId(), rule.version()) : state;
        long ts = e.ts();
        if (down) {
            if (s.offlineSince() >= 0) {
                return s; // 已在离线中：保持最早的起点
            }
            fx.schedule(e.deviceKey(), instanceKey, ts + p.offlineMinutes() * MINUTE);
            return new OfflineState(s.tenantId(), s.ruleVersion(), ts, false);
        }
        if (s.offlineSince() < 0 || ts < s.offlineSince()) {
            return s;
        }
        fx.cancelTimers(e.deviceKey(), instanceKey);
        if (s.open()) {
            DeviceScope scope = support.scope(e.tenantId(), e.deviceKey());
            if (scope == null) {
                return null;
            }
            alarms.recover(fx, e.tenantId(), rule, e.deviceKey(), scope.deviceId(), ts, "online",
                    "设备已上线");
        }
        return new OfflineState(s.tenantId(), s.ruleVersion(), -1, false);
    }

    /**
     * 定时器到期：状态仍为离线且规则未变时开告警，告警时刻 = fireAt。
     * 规则缺失 / 停用 / 版本变化返回 null（丢弃状态，不开告警）；规则把 N 调大而定时器还是旧的，重新登记后返回。
     */
    @Override
    public OfflineState onTimer(DeviceTimer t, String instanceKey, OfflineState state, Effects fx) {
        if (state == null || state.offlineSince() < 0 || state.open()) {
            return state;
        }
        AlarmRule rule = support.rule(state.tenantId(), instanceKey).orElse(null);
        if (rule == null || !rule.enabled() || rule.version() != state.ruleVersion()
                || !(rule.params() instanceof OfflineParams p)) {
            return null;
        }
        long expected = state.offlineSince() + p.offlineMinutes() * MINUTE;
        if (t.fireAt() < expected) {
            fx.schedule(t.deviceKey(), instanceKey, expected);
            return state;
        }
        DeviceScope scope = support.scope(state.tenantId(), t.deviceKey());
        if (scope == null) {
            return null;
        }
        alarms.open(fx, state.tenantId(), rule, t.deviceKey(), scope.deviceId(), t.fireAt(), "offline",
                "设备离线超过 " + p.offlineMinutes() + " 分钟");
        return new OfflineState(state.tenantId(), state.ruleVersion(), state.offlineSince(), true);
    }

    /** 规则参数变化：保留离线起点与「告警开着」，只更新版本（定时器回调里按新参数复核）。 */
    @Override
    public OfflineState onConfigChanged(String instanceKey, OfflineState state, Effects fx) {
        return state == null ? null : state.configChanged(configVersion(instanceKey));
    }

    @Override
    public byte[] encode(OfflineState state) {
        return state.encode();
    }

    @Override
    public OfflineState decode(byte[] bytes) {
        return OfflineState.decode(bytes);
    }
}
