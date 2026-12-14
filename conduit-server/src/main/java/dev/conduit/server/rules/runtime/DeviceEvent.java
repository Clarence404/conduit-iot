package dev.conduit.server.rules.runtime;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.presence.PresenceStore;

import java.util.Map;

/**
 * 规则运行时看到的一条设备消息（已解码）。
 *
 * @param streamId   总线条目 id，用作槽的「已应用位置」
 * @param ts         设备时间（上报的 ts，缺省为平台接收时间），处理器按它判断持续时间
 * @param receivedAt 平台接收时间
 * @param properties 解码后的属性；非属性类消息可为空
 * @param outOfOrder 同一设备 ts 不大于已处理最大 ts；由 {@link SlotEngine} 填写，入口传 false 即可
 * @param via        消息来源（V0.4-D）：{@code direct}（设备自己连 MQTT）或 {@code gateway:{网关 deviceKey}}（经网关），
 *                   与在线状态的 via 同一取值。处理器据此区分来源：例如离线处理器须记下设备当前的 via，忽略 via 不同的下线
 *                   （直连断开不代表经网关承载的设备离线，反之亦然）
 */
public record DeviceEvent(String streamId, long tenantId, String productKey, String deviceKey,
                          MessageType type, long ts, long receivedAt,
                          Map<String, Object> properties, boolean outOfOrder, String via) {

    public DeviceEvent {
        via = via == null ? PresenceStore.VIA_DIRECT : via;
    }

    /** 直连来源的事件（via = {@code direct}）。 */
    public DeviceEvent(String streamId, long tenantId, String productKey, String deviceKey,
                       MessageType type, long ts, long receivedAt,
                       Map<String, Object> properties, boolean outOfOrder) {
        this(streamId, tenantId, productKey, deviceKey, type, ts, receivedAt, properties, outOfOrder,
                PresenceStore.VIA_DIRECT);
    }

    /** 返回仅 outOfOrder 标记不同的副本。 */
    public DeviceEvent withOutOfOrder(boolean flag) {
        return new DeviceEvent(streamId, tenantId, productKey, deviceKey, type, ts, receivedAt,
                properties, flag, via);
    }
}
