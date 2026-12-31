package dev.conduit.server.presence;

import dev.conduit.common.message.UplinkVia;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 处理上下线事件并更新在线状态：EMQX $SYS 事件以事件自带时间为准、来源 direct；
 * 经网关的子设备上下线（V0.4-D）以平台接收时间为准、来源 gateway:{gwDk}。
 */
@Component
public class PresenceHandler {

    private static final Logger log = LoggerFactory.getLogger(PresenceHandler.class);

    private final ObjectMapper objectMapper;
    private final PresenceStore store;

    public PresenceHandler(ObjectMapper objectMapper, PresenceStore store) {
        this.objectMapper = objectMapper;
        this.store = store;
    }

    /**
     * 解析 PRESENCE_CONNECTED / PRESENCE_DISCONNECTED 消息的 JSON 并更新在线状态。
     * 事件时间取 connected_at / disconnected_at，缺失或非数字时退回平台接收时间。
     *
     * @return 解析出的事件时间（无论是否写入；流水线据此为网关的断开做掉线级联，V0.4-D——级联不要求断开生效，见
     *         {@link dev.conduit.server.device.gateway.GatewayPresenceCascade}）
     * @throws DecodeException payload 不是合法 JSON 对象（原因 MALFORMED_JSON，由流水线送入死信）
     */
    public long handle(RawMessage message) {
        JsonNode root;
        try {
            root = objectMapper.readTree(message.payload());
        } catch (IOException e) {
            throw new DecodeException(DeadReason.MALFORMED_JSON, e.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw new DecodeException(DeadReason.MALFORMED_JSON, "presence payload is not a JSON object");
        }
        boolean online = message.type() == MessageType.PRESENCE_CONNECTED;
        JsonNode time = root.get(online ? "connected_at" : "disconnected_at");
        long eventTime = time != null && time.canConvertToLong() ? time.asLong() : message.receivedAt();
        String clientIp = root.path("ipaddress").asText("");
        // 是否真正写入由 PresenceStore 记录（DEBUG）；这里只在 TRACE 留解析出的事件细节
        log.trace("Presence event parsed: deviceKey={} online={} eventTime={} clientIp={}", message.deviceKey(),
                online, eventTime, clientIp);
        String connectionless = UplinkVia.connectionless(message);
        store.apply(message.deviceKey(), online, eventTime, clientIp,
                connectionless == null ? PresenceStore.VIA_DIRECT : connectionless);
        return eventTime;
    }

    /**
     * 经网关的子设备上下线（V0.4-D spec 7，网关 {@code up/sub/login|logout} 拆出，或级联 / 解绑写出的下线）：
     * 没有 payload，事件时间取平台接收时间，来源 {@code gateway:{gwDk}}，不带 IP（上线时保留原 IP）。
     * 调用方须先完成绑定校验（下线豁免，见 {@link dev.conduit.server.pipeline.GatewayBinding}）；
     * 下线只在当前来源等于该网关时生效，由 {@link PresenceStore} 判断。
     *
     * @param message    子设备的 PRESENCE_CONNECTED / PRESENCE_DISCONNECTED 消息
     * @param gatewayKey 网关的 deviceKey
     */
    public void handleGateway(RawMessage message, String gatewayKey) {
        boolean online = message.type() == MessageType.PRESENCE_CONNECTED;
        log.trace("Gateway presence: deviceKey={} online={} eventTime={} gateway={}", message.deviceKey(), online,
                message.receivedAt(), gatewayKey);
        store.apply(message.deviceKey(), online, message.receivedAt(), "", PresenceStore.viaGateway(gatewayKey));
    }
}
