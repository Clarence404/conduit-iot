package dev.conduit.server.alarm.processor;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.alarm.AlarmEffects;
import dev.conduit.server.alarm.AlarmRule;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.RuleParams.Comparator;
import dev.conduit.server.alarm.RuleParams.ThresholdParams;
import dev.conduit.server.alarm.RuleType;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.DeviceTimer;
import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.rules.runtime.KeyedProcessor;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

/**
 * 阈值持续处理器 {@code rule.threshold}（V0.5-B spec 3.2）：完全由数据驱动，不用定时器。
 * <ul>
 *   <li>消息带该属性且满足：未在满足中则记起点 = 本条 ts；{@code ts − 起点 ≥ N 分钟}（N = 0 即本条）开告警，告警时刻 = 本条 ts。</li>
 *   <li>消息带该属性且不满足：清除满足起点；告警开着时同样累计「不满足」起点，{@code ts − 起点 ≥ M 分钟}恢复。</li>
 *   <li>缺测（消息不带该属性，或值的类型与阈值不可比）、乱序消息：不改变任何状态。</li>
 * </ul>
 * 乱序只按本规则见过的属性数据判断（ts 不大于 {@link ThresholdState#lastTs}，设备时钟），不用引擎的 {@code outOfOrder}：
 * 后者把上下线事件（EMQX 时钟）、回执（平台接收时间）也算进设备最大 ts，重连后补传的断网期间数据会被整段误判为乱序。
 * 规则改了判定参数时按新参数重新计时；只改名称、级别、邮箱等（判定指纹相同）不重新计时。
 * 比较：阈值为布尔时只比较布尔值（只允许 = / ≠），为数字时按 double 比较（INT / ENUM / DOUBLE）。
 * 告警说明用物模型的属性名称与单位（取不到时用属性标识），如「绕组温度 92.3 ℃ > 90 ℃ 持续 3 分钟」。
 * 设备离线不自动恢复（离线另有规则）。
 */
@Component
public class ThresholdProcessor implements KeyedProcessor<ThresholdState> {

    /** 处理器 id。 */
    public static final String ID = "rule.threshold";
    private static final long MINUTE = 60_000L;

    private final RuleProcessorSupport support;
    private final AlarmEffects alarms;
    private final ThingModelCache thingModels;

    public ThresholdProcessor(RuleProcessorSupport support, AlarmEffects alarms, ThingModelCache thingModels) {
        this.support = support;
        this.alarms = alarms;
        this.thingModels = thingModels;
    }

    @Override
    public String id() {
        return ID;
    }

    /** 该设备适用的阈值规则 id；失败抛出（见 {@link RuleProcessorSupport#instanceKeys}）。 */
    @Override
    public Set<String> instanceKeys(DeviceEvent e) {
        return support.instanceKeys(e, RuleType.THRESHOLD);
    }

    @Override
    public long configVersion(String instanceKey) {
        return support.configVersion(instanceKey);
    }

    /**
     * 按 spec 3.2 推进满足 / 不满足的起点，达到持续时间时经 {@link AlarmEffects} 开启或恢复告警。
     * 规则在缓存中暂时取不到时保持原状态；设备已不存在时丢弃状态。
     */
    @Override
    public ThresholdState onMessage(DeviceEvent e, String instanceKey, ThresholdState state, Effects fx) {
        AlarmRule rule = support.rule(e.tenantId(), instanceKey).orElse(null);
        if (rule == null || !(rule.params() instanceof ThresholdParams p)) {
            return state;
        }
        ThresholdState s = state == null
                ? ThresholdState.initial(e.tenantId(), rule.version(), rule.judgmentFingerprint()) : state;
        Object value = e.properties() == null ? null : e.properties().get(p.property());
        Boolean satisfied = satisfied(value, p.op(), p.value());
        long ts = e.ts();
        if (satisfied == null || ts <= s.lastTs()) {
            return s; // 缺测，或不晚于本规则已判定过的属性数据（重复 / 乱序）
        }
        if (satisfied) {
            if (s.open()) {
                return s.next(-1, -1, ts, true);
            }
            long since = s.satisfiedSince() < 0 ? ts : s.satisfiedSince();
            if (ts - since < p.durationMinutes() * MINUTE) {
                return s.next(since, -1, ts, false);
            }
            DeviceScope scope = support.scope(e.tenantId(), e.deviceKey());
            if (scope == null) {
                return null;
            }
            alarms.open(fx, e.tenantId(), rule, e.deviceKey(), scope.deviceId(), ts, format(value),
                    describe(rule, p, value, " ", p.durationMinutes()));
            return s.next(-1, -1, ts, true);
        }
        if (!s.open()) {
            return s.next(-1, -1, ts, false);
        }
        long since = s.unsatisfiedSince() < 0 ? ts : s.unsatisfiedSince();
        if (ts - since < p.recoverMinutes() * MINUTE) {
            return s.next(-1, since, ts, true);
        }
        DeviceScope scope = support.scope(e.tenantId(), e.deviceKey());
        if (scope == null) {
            return null;
        }
        alarms.recover(fx, e.tenantId(), rule, e.deviceKey(), scope.deviceId(), ts, format(value),
                describe(rule, p, value, " 不满足 ", p.recoverMinutes()));
        return s.next(-1, -1, ts, false);
    }

    /** 不使用定时器（判断完全由数据驱动），原样返回。 */
    @Override
    public ThresholdState onTimer(DeviceTimer t, String instanceKey, ThresholdState state, Effects fx) {
        return state;
    }

    /**
     * 规则版本变化：判定指纹相同只更新版本；判定参数变了则保留「告警开着」（不结束活跃告警），清空两个起点，
     * 按新参数重新计时（见 {@link ThresholdState#configChanged}）。
     */
    @Override
    public ThresholdState onConfigChanged(String instanceKey, ThresholdState state, Effects fx) {
        return state == null ? null : state.configChanged(configVersion(instanceKey), support.fingerprint(instanceKey));
    }

    @Override
    public byte[] encode(ThresholdState state) {
        return state.encode();
    }

    @Override
    public ThresholdState decode(byte[] bytes) {
        return ThresholdState.decode(bytes);
    }

    /**
     * 判断值是否满足条件。
     *
     * @return 满足 / 不满足；值缺省或类型与阈值不可比时为 null（按缺测处理）
     */
    static Boolean satisfied(Object value, Comparator op, JsonNode threshold) {
        if (value == null || threshold == null) {
            return null;
        }
        if (threshold.isBoolean()) {
            if (!(value instanceof Boolean b)) {
                return null;
            }
            return switch (op) {
                case EQ -> b == threshold.asBoolean();
                case NE -> b != threshold.asBoolean();
                default -> null;
            };
        }
        if (!threshold.isNumber() || !(value instanceof Number n)) {
            return null;
        }
        double v = n.doubleValue();
        double t = threshold.asDouble();
        if (Double.isNaN(v)) {
            return null;
        }
        int c = Double.compare(v, t);
        return switch (op) {
            case GT -> c > 0;
            case GE -> c >= 0;
            case LT -> c < 0;
            case LE -> c <= 0;
            case EQ -> c == 0;
            case NE -> c != 0;
        };
    }

    /**
     * 组装告警说明：「属性名 值 单位{sep}比较符 阈值 单位 持续 N 分钟」（N = 0 不写持续）。
     * 开启时 sep 为空格（「绕组温度 92.3 ℃ > 90 ℃ 持续 3 分钟」），恢复时为「 不满足 」。
     */
    private String describe(AlarmRule rule, ThresholdParams p, Object value, String sep, int minutes) {
        PropertySpec spec = property(rule.productKey(), p.property());
        String name = spec == null || spec.name() == null || spec.name().isBlank() ? p.property() : spec.name();
        String unit = spec == null || spec.unit() == null || spec.unit().isBlank() ? "" : " " + spec.unit();
        Object threshold = p.value().isBoolean() ? (Object) p.value().asBoolean() : p.value().numberValue();
        return name + " " + format(value) + unit + sep + symbol(p.op()) + " " + format(threshold) + unit
                + (minutes > 0 ? " 持续 " + minutes + " 分钟" : "");
    }

    /** 物模型里的属性定义；产品或属性不存在时为 null（说明退回属性标识）。 */
    private PropertySpec property(String productKey, String identifier) {
        Map<String, PropertySpec> props = thingModels.find(productKey).map(ProductProfile::properties).orElse(null);
        return props == null ? null : props.get(identifier);
    }

    /** 值的文字：浮点去掉末尾的 0（93.0 → 93），其余原样。 */
    static String format(Object value) {
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isFinite(d)) {
                return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
            }
        }
        if (value instanceof BigDecimal b) {
            return b.stripTrailingZeros().toPlainString();
        }
        return String.valueOf(value);
    }

    private static String symbol(Comparator op) {
        return switch (op) {
            case GT -> ">";
            case GE -> "≥";
            case LT -> "<";
            case LE -> "≤";
            case EQ -> "=";
            case NE -> "≠";
        };
    }
}
