package dev.conduit.server.credential;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;

import java.io.IOException;

/**
 * 设备凭据轮换确认（topic {@code up/credential}）的解析与校验，格式见 V0.4-B spec 4.3：{@code {"id","code","message"}}。
 * 任何不合法都抛 {@link DecodeException}（{@link DeadReason#INVALID_CREDENTIAL_ACK}），流水线据此进死信、不改变轮换状态。
 * 其他字段忽略。含 NUL 字符的 id 或 message 不合法（PostgreSQL 的 text 不能保存）。异常消息只说明哪一项不合法。
 */
public final class CredentialAckParser {

    /** 轮换 id 最长字符数（协议约定 1～64）。 */
    static final int MAX_ID_LENGTH = 64;
    /** message 最长字符数（按 Unicode 码点计，与 varchar(256) 一致）。 */
    static final int MAX_MESSAGE_LENGTH = 256;

    private static final char NUL = 0;
    private static final ObjectReader READER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .reader();

    /**
     * 解析后的确认。
     *
     * @param id      轮换 id
     * @param code    0 表示新密钥已持久保存，非 0 表示拒绝
     * @param message 可为 null
     */
    public record CredentialAck(String id, int code, String message) {
    }

    private CredentialAckParser() {
    }

    /**
     * 解析确认报文。
     *
     * @throws DecodeException INVALID_CREDENTIAL_ACK：不是 JSON 对象；id 缺失、不是字符串、为空、超过 64 字符或含 NUL；
     *                         code 缺失或不是 int 范围内的整数；message 不是字符串、超过 256 字符或含 NUL（JSON null 视为未提供）
     */
    public static CredentialAck parse(byte[] payload) {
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
        if (id.asText().indexOf(NUL) >= 0) {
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
            if (text.indexOf(NUL) >= 0) {
                throw invalid("message contains NUL");
            }
            message = text;
        }
        return new CredentialAck(id.asText(), code.intValue(), message);
    }

    private static DecodeException invalid(String why) {
        return new DecodeException(DeadReason.INVALID_CREDENTIAL_ACK, why);
    }
}
