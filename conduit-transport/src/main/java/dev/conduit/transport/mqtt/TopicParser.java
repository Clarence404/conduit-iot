package dev.conduit.transport.mqtt;

import dev.conduit.common.message.MessageType;

import java.util.Optional;

/**
 * MQTT topic 解析器（纯函数）：把设备上行 topic、网关批量 topic 与 EMQX 的 $SYS 上下线 topic 映射为 {@link ParsedTopic}，
 * 供 {@link MqttProtocolAdapter} 决定消息的产品、设备与类型。
 */
public final class TopicParser {

    private TopicParser() {
    }

    /**
     * 解析 topic。以 {@code $SYS/} 开头按上下线事件解析，否则按设备上行 topic 解析。
     *
     * @return 解析结果；格式不符、段为空或类型未知时返回 empty（调用方丢弃该消息）
     */
    public static Optional<ParsedTopic> parse(String topic) {
        return topic.startsWith("$SYS/") ? parseSystemTopic(topic) : parseDeviceTopic(topic);
    }

    /**
     * conduit/{productKey}/{deviceKey}/up/{property|event|reply|shadow|credential|ota|collector}；reply 为设备对下行指令的回执，
     * shadow 为影子上报，credential 为凭据轮换确认。另有 6 段的网关 topic，见 {@link #parseGatewayTopic}。
     */
    private static Optional<ParsedTopic> parseDeviceTopic(String topic) {
        String[] p = topic.split("/", -1);
        if (p.length == 6) {
            return parseGatewayTopic(p);
        }
        if (p.length != 5 || !"conduit".equals(p[0]) || !"up".equals(p[3])
                || p[1].isEmpty() || p[2].isEmpty()) {
            return Optional.empty();
        }
        MessageType type = switch (p[4]) {
            case "property" -> MessageType.PROPERTY;
            case "event" -> MessageType.EVENT;
            case "reply" -> MessageType.COMMAND_REPLY;
            case "shadow" -> MessageType.SHADOW;
            case "credential" -> MessageType.CREDENTIAL_ACK;
            case "ota" -> MessageType.OTA;
            case "collector" -> MessageType.COLLECTOR;
            default -> null;
        };
        return Optional.ofNullable(type).map(t -> new ParsedTopic(p[1], p[2], t));
    }

    /**
     * 网关批量 topic conduit/{gwPk}/{gwDk}/up/sub/{login|logout|property|reply|shadow}（V0.4-D spec 6.1）：
     * 段全在网关自己的 Key 下（EMQX ACL 已限制网关只能发自己的 topic，transport 直接信任 gwDk）。其余子类型不识别。
     */
    private static Optional<ParsedTopic> parseGatewayTopic(String[] p) {
        if (!"conduit".equals(p[0]) || !"up".equals(p[3]) || !"sub".equals(p[4])
                || p[1].isEmpty() || p[2].isEmpty()) {
            return Optional.empty();
        }
        MessageType type = switch (p[5]) {
            case "login" -> MessageType.PRESENCE_CONNECTED;
            case "logout" -> MessageType.PRESENCE_DISCONNECTED;
            case "property" -> MessageType.PROPERTY;
            case "reply" -> MessageType.COMMAND_REPLY;
            case "shadow" -> MessageType.SHADOW;
            default -> null;
        };
        return Optional.ofNullable(type).map(t -> new ParsedTopic(p[1], p[2], t, true));
    }

    /** $SYS/brokers/{node}/clients/{clientid}/{connected|disconnected} */
    private static Optional<ParsedTopic> parseSystemTopic(String topic) {
        String[] p = topic.split("/", -1);
        if (p.length != 6 || !"brokers".equals(p[1]) || !"clients".equals(p[3]) || p[4].isEmpty()) {
            return Optional.empty();
        }
        MessageType type = switch (p[5]) {
            case "connected" -> MessageType.PRESENCE_CONNECTED;
            case "disconnected" -> MessageType.PRESENCE_DISCONNECTED;
            default -> null;
        };
        return Optional.ofNullable(type).map(t -> new ParsedTopic(null, p[4], t));
    }
}
