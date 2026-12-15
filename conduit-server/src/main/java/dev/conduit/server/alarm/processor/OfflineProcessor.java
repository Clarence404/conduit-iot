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
 * 离线超时处理器 {@code rule.offline}（V0.5-B spec 3.3）：离线由 EMQX 下线事件判定，不依据「一段时间没数据」。
 * <ul>
 *   <li>下线事件：离线起点 = 事件 ts，登记定时器 {@code fireAt = 起点 + N 分钟}。</li>
 *   <li>上线证据：上线事件（ts ≥ 起点，时刻 = 事件 ts），或离线后的属性上报（只有属性上报算作数据上线证据；设备时间与平台接收时间都晚于起点 10 秒以上，
 *       时刻 = 平台接收时间）。取消定时器；告警开着、或距起点已满 N 分钟时恢复，恢复时刻 = 上线时刻。
 *       满 N 分钟时不看内存里的「开着」：换主重放时上线事件可能先于定时器被处理（存档早于定时器触发），
 *       而原持有者已经开过告警；恢复以数据库为准、按键幂等，没有活跃告警时只写键行。</li>
 *   <li>定时器到期：仍为离线、设备与租户仍启用则开告警，告警时刻 = fireAt。</li>
 *   <li>上下线事件只与上下线事件比较先后（EMQX 时钟，{@link OfflineState#lastPresenceTs}），早于已处理事件的忽略；
 *       不用引擎按设备时间标的 {@code outOfOrder}（设备时钟快于 EMQX 时下线事件会被误判为乱序）。</li>
 * </ul>
 * 定时器回调没有经过 {@code instanceKeys} / {@code onConfigChanged}，因此回调里自己复核规则：缺失、停用时丢弃状态；
 * 版本变了（离线设备收不到 {@code onConfigChanged}）则自己应用配置变化、按新 N 重新判断（未到新时刻就重新登记）。
 * 规则创建前已离线的设备不回溯。
 */
@Component
public class OfflineProcessor implements KeyedProcessor<OfflineState> {

    /** 处理器 id。 */
    public static final String ID = "rule.offline";
    private static final long MINUTE = 60_000L;
    /** 数据作为上线证据时须晚于离线起点的宽限（同在线状态由数据复活的 10 秒规则）。 */
    static final long DATA_GRACE_MS = 10_000L;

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
     * 处理上下线事件与离线后的数据（上线证据），其他情况原样返回状态。规则暂时取不到时保持原状态；设备已不存在时丢弃状态。
     */
    @Override
    public OfflineState onMessage(DeviceEvent e, String instanceKey, OfflineState state, Effects fx) {
        boolean down = e.type() == MessageType.PRESENCE_DISCONNECTED;
        boolean up = e.type() == MessageType.PRESENCE_CONNECTED;
        if (!down && !up && (e.type() != MessageType.PROPERTY || state == null || state.offlineSince() < 0)) {
            // 只有属性上报算作数据上线证据：发送报告由 transport 生成，回执与事件的 ts 取接收时间，都不代表设备在线
            return state; // 在线时的数据不影响离线判定
        }
        AlarmRule rule = support.rule(e.tenantId(), instanceKey).orElse(null);
        if (rule == null || !(rule.params() instanceof OfflineParams p)) {
            return state;
        }
        OfflineState s = state == null ? OfflineState.online(e.tenantId(), rule.version()) : state;
        if (!down && !up) {
            // 数据上线证据：断开前发出、稍晚送达或积压中晚到的数据不算（两个时钟都要晚于起点 + 宽限）
            long since = s.offlineSince();
            if (e.ts() <= since + DATA_GRACE_MS || e.receivedAt() <= since + DATA_GRACE_MS) {
                return s;
            }
            return backOnline(e, instanceKey, rule, p, s, e.receivedAt(), "data", "设备有数据上报", fx);
        }
        long ts = e.ts();
        if (ts < s.lastPresenceTs()) {
            return s; // 早于已处理的上下线事件（EMQX 时钟）
        }
        s = s.withPresence(ts);
        if (down) {
            if (s.offlineSince() >= 0) {
                return s; // 已在离线中：保持最早的起点
            }
            fx.schedule(e.deviceKey(), instanceKey, ts + p.offlineMinutes() * MINUTE);
            return new OfflineState(s.tenantId(), s.ruleVersion(), ts, s.lastPresenceTs(), false);
        }
        if (s.offlineSince() < 0 || ts < s.offlineSince()) {
            return s;
        }
        return backOnline(e, instanceKey, rule, p, s, ts, "online", "设备已上线", fx);
    }

    /**
     * 设备回到在线：取消定时器；内存里告警开着、或距离线起点已满 N 分钟（告警应已开过，见类注释）时恢复，时刻 = {@code at}。
     *
     * @return 在线状态；设备已不存在时为 null
     */
    private OfflineState backOnline(DeviceEvent e, String instanceKey, AlarmRule rule, OfflineParams p,
                                    OfflineState s, long at, String value, String reason, Effects fx) {
        fx.cancelTimers(e.deviceKey(), instanceKey);
        if (s.open() || at - s.offlineSince() >= p.offlineMinutes() * MINUTE) {
            DeviceScope scope = support.scope(e.tenantId(), e.deviceKey());
            if (scope == null) {
                return null;
            }
            alarms.recover(fx, e.tenantId(), rule, e.deviceKey(), scope.deviceId(), at, value, reason);
        }
        return new OfflineState(s.tenantId(), s.ruleVersion(), -1, s.lastPresenceTs(), false);
    }

    /**
     * 定时器到期：状态仍为离线时按当前规则复核后开告警，告警时刻 = fireAt。
     * 规则缺失 / 停用、设备已不存在或已停用 / 退役、租户已停用：返回 null（丢弃状态，不开告警）。
     * 规则版本变了：先应用配置变化（保留离线起点），按新 N 判断；定时器早于新的到期时刻则重新登记后返回。
     */
    @Override
    public OfflineState onTimer(DeviceTimer t, String instanceKey, OfflineState state, Effects fx) {
        if (state == null || state.offlineSince() < 0 || state.open()) {
            return state;
        }
        AlarmRule rule = support.rule(state.tenantId(), instanceKey).orElse(null);
        if (rule == null || !rule.enabled() || !(rule.params() instanceof OfflineParams p)) {
            return null;
        }
        DeviceScope scope = support.scope(state.tenantId(), t.deviceKey());
        if (scope == null || !scope.active()) {
            return null;
        }
        OfflineState s = state.ruleVersion() == rule.version() ? state : state.configChanged(rule.version());
        long expected = s.offlineSince() + p.offlineMinutes() * MINUTE;
        if (t.fireAt() < expected) {
            fx.schedule(t.deviceKey(), instanceKey, expected);
            return s;
        }
        alarms.open(fx, s.tenantId(), rule, t.deviceKey(), scope.deviceId(), t.fireAt(), "offline",
                "设备离线超过 " + p.offlineMinutes() + " 分钟");
        return new OfflineState(s.tenantId(), s.ruleVersion(), s.offlineSince(), s.lastPresenceTs(), true);
    }

    /** 规则参数变化：保留离线起点与「告警开着」，只更新版本（已登记的定时器在回调里按新 N 复核）。 */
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
