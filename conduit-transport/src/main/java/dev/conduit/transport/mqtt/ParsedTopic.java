package dev.conduit.transport.mqtt;

import dev.conduit.common.message.MessageType;

/**
 * {@link TopicParser} 的解析结果：从 MQTT topic 得到的路由信息。
 *
 * <p>网关 topic {@code conduit/{gwPk}/{gwDk}/up/sub/{login|logout|property|reply|shadow}}（V0.4-D）解析为
 * gateway = true：productKey / deviceKey 是网关自己的，type 即子类型（login → PRESENCE_CONNECTED、
 * logout → PRESENCE_DISCONNECTED、property → PROPERTY、reply → COMMAND_REPLY、shadow → SHADOW），
 * 报文由 {@link GatewayBatchSplitter} 拆成每台子设备一条。
 *
 * @param productKey 产品 Key；$SYS 上下线 topic 不含产品，为 null
 * @param deviceKey  设备 Key（设备 topic 中的段，或上下线 topic 中的 clientId）；网关 topic 为网关的 Key
 * @param type       消息类型；网关 topic 为拆出的子设备消息的类型
 * @param gateway    是否为网关批量 topic {@code up/sub/*}
 */
public record ParsedTopic(String productKey, String deviceKey, MessageType type, boolean gateway) {

    /** 直连设备或上下线 topic（非网关）。 */
    public ParsedTopic(String productKey, String deviceKey, MessageType type) {
        this(productKey, deviceKey, type, false);
    }
}
