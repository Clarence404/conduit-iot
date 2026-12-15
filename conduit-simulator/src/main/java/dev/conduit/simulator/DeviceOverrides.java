package dev.conduit.simulator;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 每台模拟设备的可变状态：指令（开关阀、有功限值）改变它，{@link #wrap} 把它叠加到读数来源上，
 * 使演示中下发指令后，曲线与最新值随之变化。状态由指令线程写、上报线程读，字段为 volatile。
 */
public final class DeviceOverrides {

    static final String WATER_METER = "智能水表";
    static final String INVERTER = "光伏逆变器";

    static final String TEMP_CONTROLLER = "变压器温控器";

    private final Double pacMax;
    /** 未设置超温阈值时设备按此值（℃）工作并上报。 */
    static final double DEFAULT_ALARM_THRESHOLD = 100.0;

    /** 「周期越限」的周期长度（毫秒）：V0.5-B 演示规则「绕组温度 > 90 ℃ 持续 3 分钟」每 10 分钟触发、恢复一次。 */
    static final long OVERHEAT_CYCLE_MILLIS = 10 * 60_000L;
    /** 每个周期中越限的时长（毫秒）：大于规则的 3 分钟持续时间，留出上报间隔的余量。 */
    static final long OVERHEAT_MILLIS = 4 * 60_000L;
    /** 越限段的温度从该值（℃）线性升到 {@link #OVERHEAT_PEAK}。 */
    static final double OVERHEAT_BASE = 92.0;
    static final double OVERHEAT_PEAK = 95.0;

    /** 「周期越限」设备的 Key（相位由它决定）；null 表示不越限。 */
    private volatile String overheatingKey;

    /** 超温阈值（℃）；null 表示尚未设置，按默认值工作。 */
    private volatile Double alarmThreshold;
    private volatile boolean valveOpen = true;
    private volatile boolean valveCommanded;
    private volatile int powerLimitPercent = 100;

    /** @param pacMax 物模型中 pac 的上限；没有时为 null，限值按原读数的百分比计算 */
    public DeviceOverrides(Double pacMax) {
        this.pacMax = pacMax;
    }

    /** 无 pac 上限的状态（非逆变器设备）。 */
    public DeviceOverrides() {
        this(null);
    }

    /** 阀门当前是否开启，默认开启。 */
    public boolean valveOpen() {
        return valveOpen;
    }

    /** 记录一次开关阀指令；此后读数中的 valve 以该状态为准。 */
    public void setValveOpen(boolean open) {
        this.valveOpen = open;
        this.valveCommanded = true;
    }

    /** 有功输出限值（占额定的百分比），默认 100。 */
    public int powerLimitPercent() {
        return powerLimitPercent;
    }

    /** 记录一次有功限值指令。 */
    public void setPowerLimitPercent(int percent) {
        this.powerLimitPercent = percent;
    }

    /** 超温阈值（℃），尚未通过设备影子设置时为 null。 */
    public Double alarmThreshold() {
        return alarmThreshold;
    }

    /** 记录超温阈值；此后温控器读数中的 overTemp 为「绕组温度大于阈值」，并上报阈值本身。 */
    public void setAlarmThreshold(double threshold) {
        this.alarmThreshold = threshold;
    }

    /**
     * 让温控器每 {@link #OVERHEAT_CYCLE_MILLIS} 有 {@link #OVERHEAT_MILLIS} 绕组温度为 92～95 ℃（演示告警规则）。
     * 相位按设备 Key 确定（同 {@link IntermittentSchedule#phaseOffset}），同一时刻结论固定，与读数时间戳（设备时间）对齐。
     */
    public void setOverheating(String deviceKey) {
        this.overheatingKey = deviceKey;
    }

    /**
     * 周期越限中的绕组温度：不在越限段返回 null；越限段内按段内进度从 92 ℃ 线性升到 95 ℃，保留 1 位小数（同物模型精度）。
     */
    static Double overheatTemperature(String deviceKey, long epochMillis) {
        long pos = Math.floorMod(epochMillis + IntermittentSchedule.phaseOffset(deviceKey), OVERHEAT_CYCLE_MILLIS);
        if (pos >= OVERHEAT_MILLIS) {
            return null;
        }
        double t = OVERHEAT_BASE + (OVERHEAT_PEAK - OVERHEAT_BASE) * pos / OVERHEAT_MILLIS;
        return Math.round(t * 10) / 10.0;
    }

    /**
     * 把状态叠加到读数来源上。水表：关阀时 flow 与 valve 为 0；收到过开关阀指令后开阀时 valve 为 1、flow 取原值。
     * 逆变器：pac 不超过 pacMax × 限值 / 100（无 pacMax 时为原值 × 限值 / 100）。
     * 温控器：设了周期越限时越限段内 oilTemp 换为 92～95 ℃；overTemp 按（替换后的）绕组温度与超温阈值计算。
     * 其他产品，以及读数里没有对应测点时，原样透传；不修改 base 返回的映射。
     *
     * @param productName 产品名称，决定套用哪种行为
     */
    public ReadingSource wrap(ReadingSource base, String productName) {
        if (WATER_METER.equals(productName)) {
            return (ts, seconds) -> {
                Map<String, Object> reading = new LinkedHashMap<>(base.next(ts, seconds));
                if (!valveOpen) {
                    zero(reading, "flow");
                    zero(reading, "valve");
                } else if (valveCommanded && reading.containsKey("valve")) {
                    reading.put("valve", 1L);
                }
                return reading;
            };
        }
        if (INVERTER.equals(productName)) {
            return (ts, seconds) -> {
                Map<String, Object> reading = new LinkedHashMap<>(base.next(ts, seconds));
                if (reading.get("pac") instanceof Number pac) {
                    double original = pac.doubleValue();
                    double scale = powerLimitPercent / 100.0;
                    double limited = pacMax != null ? Math.min(original, pacMax * scale) : original * scale;
                    if (limited != original) {
                        reading.put("pac", limited);
                    }
                }
                // 有功限值本身也上报（物模型里有该属性才写，避免产生未定义测点）
                if (reading.containsKey("powerLimit")) {
                    reading.put("powerLimit", (long) powerLimitPercent);
                }
                return reading;
            };
        }
        if (TEMP_CONTROLLER.equals(productName)) {
            return (ts, seconds) -> {
                Map<String, Object> reading = new LinkedHashMap<>(base.next(ts, seconds));
                String hotKey = overheatingKey;
                if (hotKey != null && reading.containsKey("oilTemp")) {
                    Double hot = overheatTemperature(hotKey, ts);
                    if (hot != null) {
                        reading.put("oilTemp", hot);
                    }
                }
                Double set = alarmThreshold;
                double threshold = set != null ? set : DEFAULT_ALARM_THRESHOLD;
                if (reading.containsKey("alarmThreshold")) {
                    reading.put("alarmThreshold", threshold);
                }
                if (reading.containsKey("overTemp") && reading.get("oilTemp") instanceof Number temp) {
                    reading.put("overTemp", temp.doubleValue() > threshold);
                }
                return reading;
            };
        }
        return base;
    }

    /** 把已有测点置 0，保持原有的数值类型（整数仍为 Long）；没有该测点则不添加。 */
    private static void zero(Map<String, Object> reading, String identifier) {
        Object value = reading.get(identifier);
        if (value == null) {
            return;
        }
        reading.put(identifier, value instanceof Double || value instanceof Float ? (Object) 0.0 : (Object) 0L);
    }
}
