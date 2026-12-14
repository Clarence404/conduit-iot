package dev.conduit.transport.mqtt;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.common.device.DeviceKeyRules;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 网关批量报文拆分器（纯函数，V0.4-D spec 4、6.1）：把网关 topic {@code up/sub/*} 的一条报文拆成每台子设备一条
 * {@link RawMessage}，交给合批器按子设备 deviceKey 写入各自所在的上行流。
 *
 * <p>只拆外层结构、只校验子设备 Key 的格式，不解析物模型：属性条目的 ts / params（或 flat-json 的平铺测点）原样保留，
 * 由 server 按子设备产品的解码器处理；条目内容不合格不在这里判断。数字按原文精度保留（BigDecimal，不去尾零）。
 *
 * <p>拆出的消息：productKey 为 null（server 取子设备身份里的产品）、deviceKey 为子设备 Key、type 为 topic 子类型、
 * receivedAt 为整条报文的接收时间、attributes 含 {@code gateway}（网关 Key）、{@code gatewayProductKey}、{@code topic}。
 * payload：login / logout 为空；property / reply / shadow 为条目对象去掉 {@code deviceKey} 后的紧凑 JSON，即与直连报文相同。
 *
 * <p>整条报文不合格（超过 256 KiB、非 JSON 对象、devices 缺失 / 为空 / 超过 200 个、条目不是要求的形状、
 * 子设备 Key 缺失或非法）返回 {@link SplitResult#invalid}，原因码写进死信 {@code INVALID_GATEWAY_BATCH} 的 detail。
 */
public final class GatewayBatchSplitter {

    /** 整条报文的字节上限。 */
    static final int MAX_PAYLOAD_BYTES = 256 * 1024;
    /** 一条报文最多的子设备条目数。 */
    static final int MAX_ENTRIES = 200;
    /** 批次 id 的最大长度（与直连可靠上报一致）。 */
    private static final int MAX_ID_LENGTH = 128;

    /** 保留数字原文精度：浮点读成 BigDecimal 且不去尾零，写回时 220.10 仍是 220.10。 */
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)
            .nodeFactory(JsonNodeFactory.withExactBigDecimals(true))
            .build();

    private GatewayBatchSplitter() {
    }

    /**
     * 拆分结果：成功时为拆出的消息（按条目顺序，至少一条）与可选的批次 id；失败时为原因码。
     *
     * @param messages 拆出的消息；失败时为空
     * @param batchId  批次 id（只有属性批次且 id 为 1～128 字符的字符串时才有），全部写入成功后发 {@code down/sub/ack}
     * @param reason   失败原因码；成功时为 null
     */
    public record SplitResult(List<RawMessage> messages, Optional<String> batchId, String reason) {

        /** 拆分成功。 */
        static SplitResult ok(List<RawMessage> messages, Optional<String> batchId) {
            return new SplitResult(List.copyOf(messages), batchId, null);
        }

        /** 整条报文不合格。 */
        static SplitResult invalid(String reason) {
            return new SplitResult(List.of(), Optional.empty(), reason);
        }

        /** 是否拆分成功。 */
        public boolean ok() {
            return reason == null;
        }
    }

    /**
     * 拆分一条网关报文。
     *
     * @param topic      网关 topic 的解析结果（{@link ParsedTopic#gateway()} 为 true）
     * @param payload    整条报文
     * @param receivedAt 平台接收时间（毫秒），拆出的每条都用它
     * @return 拆分结果；从不抛异常（非法输入一律返回 invalid）
     */
    public static SplitResult split(ParsedTopic topic, byte[] payload, long receivedAt) {
        if (payload == null || payload.length > MAX_PAYLOAD_BYTES) {
            return SplitResult.invalid("PAYLOAD_TOO_LARGE");
        }
        JsonNode root;
        try {
            root = JSON.readTree(payload);
        } catch (IOException e) {
            return SplitResult.invalid("INVALID_JSON");
        }
        if (root == null || !root.isObject()) {
            return SplitResult.invalid("INVALID_JSON");
        }
        JsonNode devices = root.get("devices");
        if (devices == null || !devices.isArray()) {
            return SplitResult.invalid("MISSING_DEVICES");
        }
        if (devices.isEmpty()) {
            return SplitResult.invalid("EMPTY_DEVICES");
        }
        if (devices.size() > MAX_ENTRIES) {
            return SplitResult.invalid("TOO_MANY_ENTRIES");
        }
        Map<String, String> attributes = Map.of(
                "gateway", topic.deviceKey(),
                "gatewayProductKey", topic.productKey(),
                "topic", topicOf(topic));
        boolean presence = topic.type() == MessageType.PRESENCE_CONNECTED
                || topic.type() == MessageType.PRESENCE_DISCONNECTED;
        List<RawMessage> messages = new ArrayList<>(devices.size());
        for (JsonNode entry : devices) {
            String deviceKey;
            byte[] body;
            if (presence) {
                // 登录 / 登出：devices 是子设备 Key 字符串数组，拆出的上下线消息没有报文体
                if (!entry.isTextual() || !DeviceKeyRules.isValid(entry.textValue())) {
                    return SplitResult.invalid("INVALID_DEVICE_KEY");
                }
                deviceKey = entry.textValue();
                body = new byte[0];
            } else {
                if (!entry.isObject()) {
                    return SplitResult.invalid("INVALID_ENTRY");
                }
                ObjectNode object = (ObjectNode) entry;
                JsonNode key = object.get("deviceKey");
                if (key == null || key.isNull()) {
                    return SplitResult.invalid("MISSING_DEVICE_KEY");
                }
                if (!key.isTextual() || !DeviceKeyRules.isValid(key.textValue())) {
                    return SplitResult.invalid("INVALID_DEVICE_KEY");
                }
                deviceKey = key.textValue();
                object.remove("deviceKey");
                try {
                    body = JSON.writeValueAsBytes(object);
                } catch (JsonProcessingException e) {
                    return SplitResult.invalid("INVALID_ENTRY");
                }
            }
            messages.add(new RawMessage(null, deviceKey, topic.type(), body, receivedAt, attributes));
        }
        return SplitResult.ok(messages, topic.type() == MessageType.PROPERTY ? batchId(root) : Optional.empty());
    }

    /** 顶层 id 为 1～128 字符的字符串时启用批次回执；其他情况只是不回执，不算报文不合格（与直连一致）。 */
    private static Optional<String> batchId(JsonNode root) {
        JsonNode id = root.get("id");
        if (id == null || !id.isTextual() || id.textValue().isEmpty() || id.textValue().length() > MAX_ID_LENGTH) {
            return Optional.empty();
        }
        return Optional.of(id.textValue());
    }

    /** 由解析结果还原网关 topic（子类型与消息类型一一对应），写进每条拆出消息的 topic 属性。 */
    static String topicOf(ParsedTopic topic) {
        String sub = switch (topic.type()) {
            case PRESENCE_CONNECTED -> "login";
            case PRESENCE_DISCONNECTED -> "logout";
            case PROPERTY -> "property";
            case COMMAND_REPLY -> "reply";
            case SHADOW -> "shadow";
            default -> throw new IllegalArgumentException("not a gateway sub type: " + topic.type());
        };
        return "conduit/%s/%s/up/sub/%s".formatted(topic.productKey(), topic.deviceKey(), sub);
    }
}
