package dev.conduit.common.command;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link DownlinkCommand} 与 Redis Stream 字段之间的转换。
 * 字段：cid、pk、dk、topic、payload、expiresAt，非指令条目另有 kind（SHADOW / CREDENTIAL）；payload 为 JSON 文本，原样存放。
 * 指令条目不写 kind（与旧版条目格式一致），读取时缺 kind 按 COMMAND 解析。
 */
public final class DownlinkCodec {

    static final String COMMAND_ID = "cid";
    static final String PRODUCT_KEY = "pk";
    static final String DEVICE_KEY = "dk";
    static final String TOPIC = "topic";
    static final String PAYLOAD = "payload";
    static final String EXPIRES_AT = "expiresAt";
    static final String KIND = "kind";

    private DownlinkCodec() {
    }

    /** 编码为 Stream 字段。 */
    public static Map<String, String> toFields(DownlinkCommand c) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put(COMMAND_ID, c.commandId());
        fields.put(PRODUCT_KEY, c.productKey());
        fields.put(DEVICE_KEY, c.deviceKey());
        fields.put(TOPIC, c.topic());
        fields.put(PAYLOAD, c.payload());
        fields.put(EXPIRES_AT, Long.toString(c.expiresAt()));
        if (c.kind() != DownlinkCommand.Kind.COMMAND) {
            fields.put(KIND, c.kind().name());
        }
        return fields;
    }

    /**
     * 从 Stream 字段还原指令。
     *
     * @throws IllegalArgumentException 必需字段缺失，expiresAt 不是数字，或 kind 不认识（kind 缺省为 COMMAND）
     */
    public static DownlinkCommand fromFields(Map<String, String> fields) {
        return new DownlinkCommand(require(fields, COMMAND_ID), require(fields, PRODUCT_KEY),
                require(fields, DEVICE_KEY), require(fields, TOPIC), require(fields, PAYLOAD),
                Long.parseLong(require(fields, EXPIRES_AT)), kindOf(fields.get(KIND)));
    }

    private static DownlinkCommand.Kind kindOf(String raw) {
        return raw == null ? DownlinkCommand.Kind.COMMAND : DownlinkCommand.Kind.valueOf(raw);
    }

    private static String require(Map<String, String> fields, String key) {
        String value = fields.get(key);
        if (value == null) {
            throw new IllegalArgumentException("下行流条目缺少字段 " + key);
        }
        return value;
    }
}
