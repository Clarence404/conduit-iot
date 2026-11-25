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
 */
public record DownlinkCommand(String commandId, String productKey, String deviceKey, String topic,
                              String payload, long expiresAt) {

    public DownlinkCommand {
        Objects.requireNonNull(commandId, "commandId");
        Objects.requireNonNull(productKey, "productKey");
        Objects.requireNonNull(deviceKey, "deviceKey");
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(payload, "payload");
    }
}
