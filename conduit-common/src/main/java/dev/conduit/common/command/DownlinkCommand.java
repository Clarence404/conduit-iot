package dev.conduit.common.command;

import java.util.Objects;

/**
 * 一条待下发给设备的指令，经下行流从 server 交给 transport。
 *
 * @param commandId 指令 id（{@code c-} + ULID），同时是协议中的 {@code id}
 * @param productKey 产品 Key
 * @param deviceKey  设备 Key
 * @param topic      相对 topic 后缀（如 {@code down/service}），transport 拼为 {@code conduit/{pk}/{dk}/<后缀>}
 * @param payload    已序列化的下发报文（JSON 文本）
 * @param expiresAt  过期时刻（毫秒），超过后 transport 不再下发
 * @param kind       条目种类：{@link Kind#COMMAND} 设备指令（transport 回写发送报告）；
 *                   {@link Kind#SHADOW} 影子下发（尽力投递，不写发送报告）；
 *                   {@link Kind#CREDENTIAL} 凭据轮换下发（同影子，payload 为密文）；
 *                   {@link Kind#OTA} 固件升级通知（同影子，payload 含令牌，禁止写日志）；
 *                   {@link Kind#DISCONNECT} 断开一批设备的 MQTT 连接（不发布消息，见 {@link DisconnectRequest}）
 * @param fullTopic  完整 MQTT topic（V0.4-D），可空：非空时 transport 原样发布到它（如经网关下发的
 *                   {@code conduit/{gwPk}/{gwDk}/down/sub/service}）；为空时按 {@code topic} 后缀与本设备拼出（旧条目都为空）。
 *                   productKey / deviceKey 仍是目标设备（子设备）的，发送报告按它们与 commandId 回写
 */
public record DownlinkCommand(String commandId, String productKey, String deviceKey, String topic,
                              String payload, long expiresAt, Kind kind, String fullTopic) {

    /** 下行条目种类。 */
    public enum Kind {
        /** 设备指令。 */
        COMMAND,
        /** 设备影子期望属性下发。 */
        SHADOW,
        /** 设备凭据轮换下发（payload 为密文，禁止写日志）；transport 处理方式同 SHADOW，不写发送报告。 */
        CREDENTIAL,
        /** 固件升级通知（payload 含一次性下载令牌，禁止写日志）；transport 处理方式同 SHADOW，不写发送报告。 */
        OTA,
        /** 断开一批设备的 MQTT 连接（V0.8-D）：不发布消息，transport 调 EMQX 的管理接口，见 {@link DisconnectRequest}。 */
        DISCONNECT,
        /** 发给现场采集程序的配置、变更通知与试读请求（V1.1-B）；transport 处理方式同 SHADOW，不写发送报告。 */
        COLLECTOR
    }

    /** 7 参构造：没有完整 topic（按后缀拼出，直连设备）。 */
    public DownlinkCommand(String commandId, String productKey, String deviceKey, String topic,
                           String payload, long expiresAt, Kind kind) {
        this(commandId, productKey, deviceKey, topic, payload, expiresAt, kind, null);
    }

    /** 旧 6 参构造：种类为 {@link Kind#COMMAND}。 */
    public DownlinkCommand(String commandId, String productKey, String deviceKey, String topic,
                           String payload, long expiresAt) {
        this(commandId, productKey, deviceKey, topic, payload, expiresAt, Kind.COMMAND, null);
    }

    public DownlinkCommand {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(productKey, "productKey");
        Objects.requireNonNull(deviceKey, "deviceKey");
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(payload, "payload");
    }
}
