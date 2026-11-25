package dev.conduit.server.command;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 设备指令回执（topic {@code up/reply}）的解析与校验，格式见 V0.4-A1 spec 4.2：
 * {@code {"id","code","message","data"}}。任何不合法都抛 {@link DecodeException}（{@link DeadReason#INVALID_REPLY}），
 * 流水线据此进死信、不改变指令状态。异常消息只说明哪一项不合法，不含 data 的内容。
 * 含 NUL 字符（U+0000）的 id、message 或 data（任一字段名或字符串值）同样不合法：PostgreSQL 的 text / jsonb 不能保存它，
 * 放行会让写库永久失败。
 */
public final class CommandReplyParser {

    /** 指令 id 最长字符数（协议约定 1～64）。 */
    static final int MAX_ID_LENGTH = 64;
    /** message 最长字符数（按 Unicode 码点计，与 PostgreSQL varchar(256) 一致）。 */
    static final int MAX_MESSAGE_LENGTH = 256;
    /** data 序列化后的最大字节数（UTF-8）。 */
    static final int MAX_DATA_BYTES = 4096;

    private static final ObjectReader READER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .reader();

    /**
     * 解析后的回执。
     *
     * @param id      指令 id
     * @param code    0 成功，非 0 失败，-1 为设备判定过期未执行
     * @param message 可为 null
     * @param data    JSON 对象，可为 null；原样保存到 reply_data
     */
    public record Reply(String id, int code, String message, JsonNode data) {
    }

    private CommandReplyParser() {
    }

    /**
     * 解析回执报文。
     *
     * @throws DecodeException INVALID_REPLY：不是 JSON 对象；id 缺失、不是字符串、为空或超过 64 字符；code 缺失或不是 int 范围内的整数；
     *                         message 不是字符串或超过 256 字符；data 不是对象或序列化后超过 4 KiB；id、message、data 中含 NUL 字符。
     *                         message / data 为 JSON null 视为未提供。
     */
    public static Reply parse(byte[] payload) {
        JsonNode root;
        try {
            root = READER.readTree(payload);
        } catch (JsonProcessingException e) {
            throw invalid("payload is not valid JSON");
        } catch (IOException e) {
            throw invalid("payload cannot be read");
        }
        if (root == null || !root.isObject()) {
            throw invalid("payload is not a JSON object");
        }

        JsonNode id = root.get("id");
        if (id == null || !id.isTextual() || id.asText().isEmpty() || id.asText().length() > MAX_ID_LENGTH) {
            throw invalid("id must be a string of 1-" + MAX_ID_LENGTH + " characters");
        }
        if (hasNul(id.asText())) {
            throw invalid("id contains NUL");
        }

        JsonNode code = root.get("code");
        if (code == null || !code.isIntegralNumber() || !code.canConvertToInt()) {
            throw invalid("code must be an integer");
        }

        String message = null;
        JsonNode m = root.get("message");
        if (m != null && !m.isNull()) {
            if (!m.isTextual()) {
                throw invalid("message must be a string");
            }
            String text = m.asText();
            if (text.codePointCount(0, text.length()) > MAX_MESSAGE_LENGTH) {
                throw invalid("message longer than " + MAX_MESSAGE_LENGTH + " characters");
            }
            if (hasNul(text)) {
                throw invalid("message contains NUL");
            }
            message = text;
        }

        JsonNode data = root.get("data");
        if (data != null && data.isNull()) {
            data = null;
        }
        if (data != null) {
            if (!data.isObject()) {
                throw invalid("data must be a JSON object");
            }
            if (data.toString().getBytes(StandardCharsets.UTF_8).length > MAX_DATA_BYTES) {
                throw invalid("data larger than " + MAX_DATA_BYTES + " bytes");
            }
            if (dataHasNul(data)) {
                throw invalid("data contains NUL");
            }
        }
        return new Reply(id.asText(), code.intValue(), message, data);
    }

    /** NUL 字符 U+0000。 */
    private static final char NUL = 0;

    private static boolean hasNul(String s) {
        return s.indexOf(NUL) >= 0;
    }

    /** 递归检查 data 中的字段名与字符串值是否含 NUL（data 已限制在 4 KiB，深度有限）。 */
    private static boolean dataHasNul(JsonNode node) {
        if (node.isTextual()) {
            return hasNul(node.asText());
        }
        if (node.isObject()) {
            var fields = node.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (hasNul(field.getKey()) || dataHasNul(field.getValue())) {
                    return true;
                }
            }
            return false;
        }
        if (node.isArray()) {
            for (JsonNode element : node) {
                if (dataHasNul(element)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static DecodeException invalid(String why) {
        return new DecodeException(DeadReason.INVALID_REPLY, why);
    }
}
