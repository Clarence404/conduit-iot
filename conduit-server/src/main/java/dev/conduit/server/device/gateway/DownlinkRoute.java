package dev.conduit.server.device.gateway;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 一次下行的路由（V0.4-D spec 8）：直连，或经某台网关。
 * <p>经网关时下行条目带完整 topic {@code conduit/{gwPk}/{gwDk}/down/sub/<种类>}（种类取直连后缀 {@code down/<种类>} 的末段，
 * 如 {@code down/service} → {@code down/sub/service}），报文在直连报文末尾加 {@code "deviceKey": 子设备 Key}，其余字段不变。
 * 直连时 {@link #topic} 为 null（transport 按原规则拼 topic）、{@link #payload} 原样返回，与 V0.4-D 之前逐字节相同。
 *
 * @param gatewayProductKey 网关的产品 Key；直连为 null
 * @param gatewayKey        网关的 deviceKey；直连为 null
 */
public record DownlinkRoute(String gatewayProductKey, String gatewayKey) {

    /** 直连路由。 */
    public static final DownlinkRoute DIRECT = new DownlinkRoute(null, null);

    private static final String DOWN_PREFIX = "down/";

    public DownlinkRoute {
        if ((gatewayProductKey == null) != (gatewayKey == null)) {
            throw new IllegalArgumentException("gatewayProductKey and gatewayKey must both be set or both be null");
        }
    }

    /** 经网关的路由。 */
    public static DownlinkRoute viaGateway(String gatewayProductKey, String gatewayKey) {
        return new DownlinkRoute(gatewayProductKey, gatewayKey);
    }

    /** 是否经网关。 */
    public boolean viaGateway() {
        return gatewayKey != null;
    }

    /**
     * 下行条目的完整 topic。
     *
     * @param suffix 直连的 topic 后缀，如 {@code down/service}、{@code down/shadow}
     * @return 经网关为 {@code conduit/{gwPk}/{gwDk}/down/sub/<种类>}；直连为 null（transport 按原规则拼出）
     */
    public String topic(String suffix) {
        if (!viaGateway()) {
            return null;
        }
        String kind = suffix.startsWith(DOWN_PREFIX) ? suffix.substring(DOWN_PREFIX.length()) : suffix;
        return "conduit/" + gatewayProductKey + "/" + gatewayKey + "/down/sub/" + kind;
    }

    /**
     * 下行报文：直连原样返回；经网关在 JSON 对象末尾加 {@code deviceKey}（已有同名字段时覆盖为子设备 Key）。
     *
     * @param payload   直连报文（JSON 对象文本）
     * @param deviceKey 目标子设备 Key
     * @throws IllegalStateException 经网关而报文不是 JSON 对象（调用方构造的报文，不会发生）
     */
    public String payload(String payload, String deviceKey, ObjectMapper json) {
        if (!viaGateway()) {
            return payload;
        }
        try {
            JsonNode node = json.readTree(payload);
            if (!(node instanceof ObjectNode body)) {
                throw new IllegalStateException("downlink payload is not a JSON object");
            }
            body.put("deviceKey", deviceKey);
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot add deviceKey to downlink payload", e);
        }
    }
}
