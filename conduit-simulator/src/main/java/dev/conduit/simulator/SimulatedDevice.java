package dev.conduit.simulator;

import java.util.Map;

/**
 * 一台要模拟的设备：连接凭据、上报格式（按产品解码器）与读数来源（演示电表或按物模型生成）。
 *
 * @param credentials MQTT 凭据（含产品 Key，用于拼 topic）
 * @param format      上报载荷格式
 * @param readings    每次上报的读数来源（已叠加 {@code overrides}）
 * @param productName 产品名称，决定指令响应与读数覆盖的行为；未知时为空串
 * @param overrides   指令与设备影子会改变的设备状态，与 {@code readings} 共用同一份
 * @param intermittent 是否「间歇在线」：按 {@link IntermittentSchedule} 周期性离线再上线
 * @param rejectsRotation 是否对在线轮换密钥恒回拒绝（code=1「设备不支持在线轮换」），演示「设备拒绝」
 * @param failsInstall 是否在 OTA 安装阶段恒报失败（code=3「存储空间不足」），演示升级失败（V0.4-C）
 */
public record SimulatedDevice(DeviceCredentials credentials, PayloadFormat format, ReadingSource readings,
                              String productName, DeviceOverrides overrides, boolean intermittent,
                              boolean rejectsRotation, boolean failsInstall) {

    /** 安装固件不会失败的设备。 */
    public SimulatedDevice(DeviceCredentials credentials, PayloadFormat format, ReadingSource readings,
                           String productName, DeviceOverrides overrides, boolean intermittent,
                           boolean rejectsRotation) {
        this(credentials, format, readings, productName, overrides, intermittent, rejectsRotation, false);
    }

    /** 支持在线轮换的设备。 */
    public SimulatedDevice(DeviceCredentials credentials, PayloadFormat format, ReadingSource readings,
                           String productName, DeviceOverrides overrides, boolean intermittent) {
        this(credentials, format, readings, productName, overrides, intermittent, false);
    }

    /** 常在线设备。 */
    public SimulatedDevice(DeviceCredentials credentials, PayloadFormat format, ReadingSource readings,
                           String productName, DeviceOverrides overrides) {
        this(credentials, format, readings, productName, overrides, false, false);
    }

    /** 不区分产品的设备：产品名为空串，指令只做通用响应，读数不受覆盖。 */
    public SimulatedDevice(DeviceCredentials credentials, PayloadFormat format, ReadingSource readings) {
        this(credentials, format, readings, "", new DeviceOverrides());
    }

    /**
     * 演示产品的设备：三相电表读数（{@link ReadingGenerator}，种子为 deviceKey 的哈希），
     * operatingState 为 true 时附带运行状态 st（见 {@link OperatingState}）。
     */
    public static SimulatedDevice demo(DeviceCredentials credentials, PayloadFormat format, boolean operatingState) {
        ReadingGenerator generator = new ReadingGenerator(credentials.deviceKey().hashCode());
        return new SimulatedDevice(credentials, format, (ts, intervalSeconds) -> {
            Map<String, Object> reading = generator.next(intervalSeconds);
            if (operatingState) {
                reading.put(OperatingState.IDENTIFIER, OperatingState.at(credentials.deviceKey(), ts));
            }
            return reading;
        });
    }
}
