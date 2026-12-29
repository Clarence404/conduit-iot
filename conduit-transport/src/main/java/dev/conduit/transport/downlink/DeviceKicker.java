package dev.conduit.transport.downlink;

import java.util.List;

/** 断开设备的 MQTT 连接（V0.8-D）；生产实现为 {@link EmqxDeviceKicker}。 */
@FunctionalInterface
public interface DeviceKicker {

    /**
     * 断开这些设备，没有连接的忽略；同一批可以重复调用。
     *
     * @throws RuntimeException 接口不可达或返回错误，调用方稍后重试
     */
    void kick(List<String> deviceKeys);
}
