package dev.conduit.server.rules.runtime;

import dev.conduit.common.message.MessageType;
import java.util.Map;

/**
 * 规则运行时看到的一条设备消息（已解码）。
 *
 * @param streamId   总线条目 id，用作槽的「已应用位置」
 * @param ts         设备时间（上报的 ts，缺省为平台接收时间），处理器按它判断持续时间
 * @param receivedAt 平台接收时间
 * @param properties 解码后的属性；非属性类消息可为空
 * @param outOfOrder 同一设备 ts 不大于已处理最大 ts；由 {@link SlotEngine} 填写，入口传 false 即可
 */
public record DeviceEvent(String streamId, long tenantId, String productKey, String deviceKey,
                          MessageType type, long ts, long receivedAt,
                          Map<String, Object> properties, boolean outOfOrder) {

    /** 返回仅 outOfOrder 标记不同的副本。 */
    public DeviceEvent withOutOfOrder(boolean flag) {
        return new DeviceEvent(streamId, tenantId, productKey, deviceKey, type, ts, receivedAt,
                properties, flag);
    }
}
