package dev.conduit.transport.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.UplinkVia;
import dev.conduit.transport.mqtt.GatewayBatchSplitter;
import dev.conduit.transport.mqtt.ParsedTopic;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 HTTP、CoAP 上报的正文拆成与 MQTT 上报同形的消息（纯函数，V1.1-A）。只看外层结构，不判断时间和测点：
 * 那些由 server 按产品检查，与 MQTT 相同。
 */
public final class HttpUplinkParser {

    /** 正文上限，解压后也按它算。 */
    public static final int MAX_BODY_BYTES = 256 * 1024;
    /** 一次最多的条数。 */
    static final int MAX_ITEMS = 200;

    /** 数组里一条不能用的内容：第几条（从 0 开始）与原因。 */
    public record Rejected(int index, String reason) {
    }

    /**
     * @param messages 能用的消息；整个正文不能用时为空
     * @param rejected 不能用的条目
     * @param error    整个正文不能用的原因；能用时为 null
     */
    public record Parsed(List<RawMessage> messages, List<Rejected> rejected, String error) {

        static Parsed invalid(String error) {
            return new Parsed(List.of(), List.of(), error);
        }
    }

    private HttpUplinkParser() {
    }

    /** 设备用 HTTP 报自己的数据。 */
    static Parsed own(String productKey, String deviceKey, byte[] body, long receivedAt) {
        return own(productKey, deviceKey, body, receivedAt, UplinkVia.HTTP);
    }

    /** 设备报自己的数据：正文是一个对象，或对象数组。{@code via} 见 {@link UplinkVia}。 */
    public static Parsed own(String productKey, String deviceKey, byte[] body, long receivedAt, String via) {
        JsonNode root;
        try {
            root = GatewayBatchSplitter.JSON.readTree(body);
        } catch (IOException e) {
            return Parsed.invalid("INVALID_JSON");
        }
        Map<String, String> attributes = Map.of(UplinkVia.ATTRIBUTE, via);
        if (root != null && root.isObject()) {
            return new Parsed(List.of(new RawMessage(productKey, deviceKey, MessageType.PROPERTY, body, receivedAt,
                    attributes)), List.of(), null);
        }
        if (root == null || !root.isArray()) {
            return Parsed.invalid("INVALID_JSON");
        }
        if (root.isEmpty()) {
            return Parsed.invalid("EMPTY");
        }
        if (root.size() > MAX_ITEMS) {
            return Parsed.invalid("TOO_MANY_ITEMS");
        }
        List<RawMessage> messages = new ArrayList<>(root.size());
        List<Rejected> rejected = new ArrayList<>();
        for (int i = 0; i < root.size(); i++) {
            if (!root.get(i).isObject()) {
                rejected.add(new Rejected(i, "NOT_AN_OBJECT"));
                continue;
            }
            try {
                messages.add(new RawMessage(productKey, deviceKey, MessageType.PROPERTY,
                        GatewayBatchSplitter.JSON.writeValueAsBytes(root.get(i)), receivedAt, attributes));
            } catch (JsonProcessingException e) {
                rejected.add(new Rejected(i, "NOT_AN_OBJECT"));
            }
        }
        return messages.isEmpty() ? Parsed.invalid("NO_USABLE_ITEM") : new Parsed(messages, rejected, null);
    }

    /** 网关代子设备报：格式与 MQTT 的 {@code up/sub/property} 相同，沿用同一段拆分代码。 */
    static Parsed subDevices(String productKey, String gatewayKey, byte[] body, long receivedAt) {
        GatewayBatchSplitter.SplitResult split = GatewayBatchSplitter.split(
                new ParsedTopic(productKey, gatewayKey, MessageType.PROPERTY, true), body, receivedAt);
        if (!split.ok()) {
            return Parsed.invalid(split.reason());
        }
        return new Parsed(split.messages().stream().map(m -> {
            Map<String, String> attributes = new HashMap<>(m.attributes());
            attributes.put(UplinkVia.ATTRIBUTE, UplinkVia.HTTP);
            return new RawMessage(m.productKey(), m.deviceKey(), m.type(), m.payload(), m.receivedAt(), attributes);
        }).toList(), List.of(), null);
    }
}
