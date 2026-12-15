package dev.conduit.simulator;

import java.util.List;

/**
 * 一台要模拟的网关（V0.4-D）：用网关自己的凭据连接，名下子设备的读数由它合成批次经 {@code up/sub/property} 代报，
 * 子设备的指令与影子也经它回执（见 {@link GatewaySimulator}）。子设备不再各自直连。
 *
 * @param credentials  网关的 MQTT 凭据（含网关产品 Key，用于拼 topic）
 * @param intermittent 是否「间歇在线」：按 {@link IntermittentSchedule} 周期性离线再上线，演示级联离线与重连后 login
 * @param children     名下要代报的子设备（只含启用且模拟器能生成读数的）
 */
public record SimulatedGateway(DeviceCredentials credentials, boolean intermittent, List<Child> children) {

    public SimulatedGateway {
        children = List.copyOf(children);
    }

    /**
     * 网关名下的一台子设备。
     *
     * @param deviceKey   子设备 Key（批次条目与下行报文里的 deviceKey）
     * @param format      子设备产品解码器对应的条目格式（standard-json 用 params，flat-json 测点平铺）
     * @param readings    每批生成一次读数（已叠加 {@code overrides}）
     * @param productName 子设备产品名称，决定指令响应的行为
     * @param overrides   指令与设备影子会改变的子设备状态
     */
    public record Child(String deviceKey, PayloadFormat format, ReadingSource readings, String productName,
                        DeviceOverrides overrides) {
    }
}
