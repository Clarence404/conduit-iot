package dev.conduit.server.alarm.processor;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.AlarmEffects;
import dev.conduit.server.alarm.AlarmRule;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.RuleParams.DailyParams;
import dev.conduit.server.alarm.RuleParams.Direction;
import dev.conduit.server.alarm.RuleParams.Method;
import dev.conduit.server.alarm.RuleType;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.DeviceTimer;
import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.rules.runtime.KeyedProcessor;
import dev.conduit.server.rules.runtime.RuleRuntimeMetrics;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;

/**
 * 按日累计处理器 {@code rule.daily}（V0.5-B spec 3.4）。「一天」按设备所在站点的时区（{@link DeviceScope#zone}）
 * 从 0 点到次日 0 点，数据按 ts 落入哪一天；当日值按算法得出：
 * <ul>
 *   <li>求和：当天每条上报值相加，同一 ts 的重复只加一次（去重窗口同自检计数器：数据时间 2 分钟、最多 4096 个）；</li>
 *   <li>设备当日累计：当天 ts 最大那条的值。</li>
 * </ul>
 * 判定：
 * <ul>
 *   <li>超过上限（ABOVE）：当日值首次超过限值即开告警（告警时刻 = 本条 ts）；该日结束时恢复（时刻 = 次日 0 点）。</li>
 *   <li>低于下限（BELOW）：该日结束时判定，当日值低于限值（当天没有数据也算）且未开 → 开告警（时刻 = 次日 0 点）；
 *       仍未达标且开着 → 时间线记 NOTE「仍未达标（当日值 X）」；达标且开着 → 恢复（时刻 = 次日 0 点）。</li>
 * </ul>
 * 「该日结束」由两条路径之一触发，副作用键相同（都取次日 0 点）、对同一天只判一次：
 * 定时器 {@code fireAt = 次日 0 点 + 10 分钟宽限}；或先到了更晚一天的数据（逐日判定中间的每一天，无数据的日子也判定）。
 * 判定之后到达的这些天的数据计 {@code skipped{LATE_FOR_DAY}} 并忽略；ts 比平台接收时间超前 24 小时以上的数据
 * 计 {@code skipped{FUTURE_TS}} 并忽略（不推动换日，防止一条错误的设备时钟让之后的正常数据都成为晚到数据）。
 *
 * <p><b>部分观测日</b>：状态在某天中途新建（规则生效后的第一条数据）或当天改了规则（累计被重置）时，该天只观测了一部分，
 * 结束时不判定「低于下限」：不开、不记 NOTE，已开的告警也不恢复（证据不足）。「超过上限」由数据证明，不受影响。
 *
 * <p>定时器回调不经过 {@code instanceKeys} / {@code onConfigChanged}，因此回调里自己复核规则：缺失、停用时丢弃状态；
 * 版本变了则自己应用配置变化（同 {@link #onConfigChanged}），不丢状态；设备已停用 / 退役或租户已停用时丢弃状态、不判定。
 * 规则生效（首条数据）之前的日子不回溯。只处理属性数据，先后只与本规则当天的属性数据比较（{@link DailyState#maxTs}），
 * 不用引擎的 {@code outOfOrder}（它混入了上下线事件等其他时钟）。
 */
@Component
public class DailyProcessor implements KeyedProcessor<DailyState> {

    /** 处理器 id。 */
    public static final String ID = "rule.daily";
    /** 跳过原因：所属的一天已判定之后才到的数据。 */
    static final String LATE_FOR_DAY = "LATE_FOR_DAY";
    /** 跳过原因：ts 比平台接收时间超前超过 {@link #MAX_AHEAD_MS}。 */
    static final String FUTURE_TS = "FUTURE_TS";
    /** 数据 ts 允许比平台接收时间超前的上限（按事件自带的接收时间判断，重放结果相同）。 */
    static final long MAX_AHEAD_MS = 24 * 3_600_000L;
    /** 「该日结束」定时器在次日 0 点之后的宽限。 */
    static final long GRACE_MS = 10 * 60_000L;
    /** 一条消息最多逐日补判这么多天，再多（如设备时钟跳到很远的将来）直接从新的一天开始，避免一次产生海量副作用。 */
    static final int MAX_CATCH_UP_DAYS = 366;
    private static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Shanghai");

    private final RuleProcessorSupport support;
    private final AlarmEffects alarms;
    private final ThingModelCache thingModels;
    private final RuleRuntimeMetrics metrics;

    /** Spring 装配：规则运行时关闭时没有指标 bean（此时处理器也不会被调用）。 */
    @Autowired
    public DailyProcessor(RuleProcessorSupport support, AlarmEffects alarms, ThingModelCache thingModels,
                          ObjectProvider<RuleRuntimeMetrics> metrics) {
        this(support, alarms, thingModels, metrics.getIfAvailable());
    }

    /** 测试装配：指标直接传入，可为 null。 */
    public DailyProcessor(RuleProcessorSupport support, AlarmEffects alarms, ThingModelCache thingModels,
                          RuleRuntimeMetrics metrics) {
        this.support = support;
        this.alarms = alarms;
        this.thingModels = thingModels;
        this.metrics = metrics;
    }

    @Override
    public String id() {
        return ID;
    }

    /** 该设备适用的按日累计规则 id；失败抛出（见 {@link RuleProcessorSupport#instanceKeys}）。 */
    @Override
    public Set<String> instanceKeys(DeviceEvent e) {
        return support.instanceKeys(e, RuleType.DAILY);
    }

    @Override
    public long configVersion(String instanceKey) {
        return support.configVersion(instanceKey);
    }

    /**
     * 处理带该属性数值的属性消息，其余消息原样返回状态。
     * 落在已判定日子的数据计 {@code LATE_FOR_DAY}；落在更晚一天的先逐日判定到前一天，再开始新的一天并登记它的结束定时器。
     * 规则暂时取不到时保持原状态；设备已不存在时丢弃状态。
     */
    @Override
    public DailyState onMessage(DeviceEvent e, String instanceKey, DailyState state, Effects fx) {
        if (e.type() != MessageType.PROPERTY || e.properties() == null) {
            return state;
        }
        AlarmRule rule = support.rule(e.tenantId(), instanceKey).orElse(null);
        if (rule == null || !(rule.params() instanceof DailyParams p)) {
            return state;
        }
        if (!(e.properties().get(p.property()) instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            return state;
        }
        if (e.ts() - e.receivedAt() > MAX_AHEAD_MS) {
            skipped(FUTURE_TS);
            return state;
        }
        DeviceScope scope = support.scope(e.tenantId(), e.deviceKey());
        if (scope == null) {
            return null;
        }
        ZoneId zone = zone(scope);
        long ts = e.ts();
        long d = dayOf(ts, zone);
        DailyState s = state == null ? DailyState.start(e.tenantId(), rule.version(), rule.judgmentFingerprint(), d, false) : state;
        if (d < s.day() || d <= s.finalizedThroughDay()) {
            skipped(LATE_FOR_DAY);
            return s;
        }
        long before = s.day();
        int days = 0;
        while (s.day() < d) {
            if (++days > MAX_CATCH_UP_DAYS) {
                s = DailyState.start(s.tenantId(), s.ruleVersion(), s.fingerprint(), d, s.open());
                break;
            }
            s = finalizeDay(s, rule, p, e.deviceKey(), scope.deviceId(), zone, fx);
        }
        double v = n.doubleValue();
        s = p.method() == Method.SUM ? s.addDistinct(ts, v) : s.latest(ts, v);
        if (p.direction() == Direction.ABOVE && !s.open() && s.hasValue() && s.value() > p.limit()) {
            alarms.open(fx, s.tenantId(), rule, e.deviceKey(), scope.deviceId(), ts, num(s.value()),
                    describe(rule, p, s, " > 上限 "));
            s = s.withOpen(true);
        }
        if (state == null || s.day() != before) {
            fx.schedule(e.deviceKey(), instanceKey, endFireAt(s.day(), zone));
        }
        return s;
    }

    /**
     * 「该日结束」定时器：判定状态中正在累计的那一天，进入下一天并登记下一天的结束定时器
     * （已到期的留到下一次触发，无数据的日子也因此逐日判定）。该天已由消息判定过时只重新登记。
     * 规则版本变了先自己应用配置变化（判定参数变了才清当天累计并标为部分观测、不判定低于），不丢状态；
     * 规则缺失 / 停用 / 参数类型不符、设备已不存在或已停用 / 退役、租户已停用时返回 null（丢弃状态，不判定）。
     */
    @Override
    public DailyState onTimer(DeviceTimer t, String instanceKey, DailyState state, Effects fx) {
        if (state == null) {
            return null;
        }
        AlarmRule rule = support.rule(state.tenantId(), instanceKey).orElse(null);
        if (rule == null || !rule.enabled() || !(rule.params() instanceof DailyParams p)) {
            return null;
        }
        DeviceScope scope = support.scope(state.tenantId(), t.deviceKey());
        if (scope == null || !scope.active()) {
            return null;
        }
        ZoneId zone = zone(scope);
        DailyState s = state.configChanged(rule.version(), rule.judgmentFingerprint());
        if (t.fireAt() >= endFireAt(s.day(), zone)) {
            s = finalizeDay(s, rule, p, t.deviceKey(), scope.deviceId(), zone, fx);
        }
        fx.schedule(t.deviceKey(), instanceKey, endFireAt(s.day(), zone));
        return s;
    }

    /**
     * 规则版本变化：判定指纹相同（只改了名称、级别、邮箱等）只更新版本，当天累计照旧；判定参数变了则保留「告警开着」与
     * 已判定到的日子，清空当天的累计、从下一条消息重新累计，当天标为部分观测（结束时不判定低于）。结束定时器保留不变。
     * 定时器已先应用过同一版本时原样返回。
     */
    @Override
    public DailyState onConfigChanged(String instanceKey, DailyState state, Effects fx) {
        return state == null ? null
                : state.configChanged(configVersion(instanceKey), support.fingerprint(instanceKey));
    }

    @Override
    public byte[] encode(DailyState state) {
        return state.encode();
    }

    @Override
    public DailyState decode(byte[] bytes) {
        return DailyState.decode(bytes);
    }

    /**
     * 判定状态中正在累计的一天（定时器与换日共用），返回进入下一天的状态。时刻一律取次日 0 点（站点时区），
     * 因此两条路径得到相同的副作用键。
     */
    private DailyState finalizeDay(DailyState s, AlarmRule rule, DailyParams p, String deviceKey, long deviceId,
                                   ZoneId zone, Effects fx) {
        long at = startOfDay(s.day() + 1, zone);
        boolean open = s.open();
        String value = s.hasValue() ? num(s.value()) : "无数据";
        if (p.direction() == Direction.ABOVE) {
            if (open) {
                alarms.recover(fx, s.tenantId(), rule, deviceKey, deviceId, at, value, "当日结束，次日重新累计");
                open = false;
            }
            return s.nextDay(open);
        }
        if (s.partial()) {
            return s.nextDay(open); // 部分观测日：不开、不记 NOTE、不恢复
        }
        boolean below = !s.hasValue() || s.value() < p.limit();
        if (below && !open) {
            alarms.open(fx, s.tenantId(), rule, deviceKey, deviceId, at, value, s.hasValue()
                    ? describe(rule, p, s, " < 下限 ")
                    : name(rule, p) + " 当日无数据，低于下限 " + num(p.limit()) + unit(rule, p));
            open = true;
        } else if (below) {
            alarms.note(fx, s.tenantId(), rule.id(), deviceKey, deviceId, at, s.hasValue()
                    ? "仍未达标（当日值 " + num(s.value()) + unit(rule, p) + "）"
                    : "仍未达标（当日无数据）");
        } else if (open) {
            alarms.recover(fx, s.tenantId(), rule, deviceKey, deviceId, at, value,
                    "当日累计 " + num(s.value()) + unit(rule, p) + " 达到下限 " + num(p.limit()) + unit(rule, p));
            open = false;
        }
        return s.nextDay(open);
    }

    /** 计一条跳过（规则运行时关闭时没有指标）。 */
    private void skipped(String reason) {
        if (metrics != null) {
            metrics.skipped(reason);
        }
    }

    /** ts 落在站点时区的哪一天（epochDay）。 */
    static long dayOf(long ts, ZoneId zone) {
        return Instant.ofEpochMilli(ts).atZone(zone).toLocalDate().toEpochDay();
    }

    /** 站点时区某天 0 点的毫秒（夏令时切换日按当地日历，一天可能是 23 或 25 小时）。 */
    static long startOfDay(long epochDay, ZoneId zone) {
        return LocalDate.ofEpochDay(epochDay).atStartOfDay(zone).toInstant().toEpochMilli();
    }

    /** 某天的结束定时器时刻：次日 0 点 + 宽限。 */
    static long endFireAt(long epochDay, ZoneId zone) {
        return startOfDay(epochDay + 1, zone) + GRACE_MS;
    }

    private static ZoneId zone(DeviceScope scope) {
        return scope.zone() == null ? DEFAULT_ZONE : scope.zone();
    }

    /** 「属性名 当日累计 X 单位{比较} 限值 单位」，如「日发电量 当日累计 12.5 kWh < 下限 20 kWh」。 */
    private String describe(AlarmRule rule, DailyParams p, DailyState s, String compare) {
        String unit = unit(rule, p);
        return name(rule, p) + " 当日累计 " + num(s.value()) + unit + compare + num(p.limit()) + unit;
    }

    private String name(AlarmRule rule, DailyParams p) {
        PropertySpec spec = property(rule.productKey(), p.property());
        return spec == null || spec.name() == null || spec.name().isBlank() ? p.property() : spec.name();
    }

    private String unit(AlarmRule rule, DailyParams p) {
        PropertySpec spec = property(rule.productKey(), p.property());
        return spec == null || spec.unit() == null || spec.unit().isBlank() ? "" : " " + spec.unit();
    }

    /** 物模型里的属性定义；产品或属性不存在时为 null（说明退回属性标识）。 */
    private PropertySpec property(String productKey, String identifier) {
        Map<String, PropertySpec> props = thingModels.find(productKey).map(ProductProfile::properties).orElse(null);
        return props == null ? null : props.get(identifier);
    }

    /** 数值文字：保留至多 3 位小数并去掉末尾的 0（求和的浮点误差不显示），如 30.0 → 30。 */
    static String num(double v) {
        return BigDecimal.valueOf(v).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
