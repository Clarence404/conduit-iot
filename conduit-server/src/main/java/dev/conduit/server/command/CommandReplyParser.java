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
     *                         message 不是字符串或超过 256 字符；data 不是对象或序列化后超过 4 KiB。message / data 为 JSON null 视为未提供。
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
        }
        return new Reply(id.asText(), code.intValue(), message, data);
    }

    private static DecodeException invalid(String why) {
        return new DecodeException(DeadReason.INVALID_REPLY, why);
    }
}
