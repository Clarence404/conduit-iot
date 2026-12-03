package dev.conduit.server.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * 设备影子上行报文（topic {@code up/shadow}）的解析与校验，格式见 V0.4-A2 spec 4.2：
 * <ul>
 *   <li>确认：{@code {"method":"ack","version":7,"code":0,"message":"ok","property":"powerLimit"}}，
 *   version 为非负整数，code 为 int 范围内的整数（均必填），message（≤ 256 字符）与 property 可选；property 须为属性标识
 *   （{@code ^[A-Za-z][A-Za-z0-9_]{0,63}$}，与物模型标识同一规则，不含换行等控制字符，可安全进入日志与界面）；</li>
 *   <li>请求：{@code {"method":"get"}}，其余字段忽略。</li>
 * </ul>
 * 任何不合法都抛 {@link DecodeException}（{@link DeadReason#INVALID_SHADOW}），流水线据此进死信、不改影子状态。
 * 字符串含 NUL（U+0000）同样不合法：PostgreSQL 的 text 不能保存它。异常消息只说明哪一项不合法，不含报文内容。
 */
public final class ShadowMessageParser {

    /** message 最长字符数（按 Unicode 码点计，与列 reject_message varchar(256) 一致）。 */
    static final int MAX_MESSAGE_LENGTH = 256;
    /** property 最长字符数（与列 reject_property varchar(64) 一致）。 */
    static final int MAX_PROPERTY_LENGTH = 64;

    private static final char NUL = 0;

    /** property 的格式：与物模型属性标识相同。 */
    private static final Pattern PROPERTY_IDENTIFIER = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,63}$");

    private static final ObjectReader READER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .reader();

    private ShadowMessageParser() {
    }

    /**
     * 解析报文。method 区分大小写，只接受 {@code ack} 与 {@code get}；message / property 为 JSON null 视为未提供。
     *
     * @throws DecodeException INVALID_SHADOW：不是 JSON 对象、method 未知、ack 缺 version / code 或类型与范围不对、
     *                         message / property 类型不对、为空（property）、超长或含 NUL、property 不是属性标识
     */
    public static ShadowMessage parse(byte[] payload) {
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
        JsonNode method = root.get("method");
        if (method == null || !method.isTextual()) {
            throw invalid("method must be a string");
        }
        return switch (method.asText()) {
            case "get" -> new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null);
            case "ack" -> parseAck(root);
            default -> throw invalid("unknown method");
        };
    }

    private static ShadowMessage parseAck(JsonNode root) {
        JsonNode version = root.get("version");
        if (version == null || !version.isIntegralNumber() || !version.canConvertToLong() || version.asLong() < 0) {
            throw invalid("version must be a non-negative integer");
        }
        JsonNode code = root.get("code");
        if (code == null || !code.isIntegralNumber() || !code.canConvertToInt()) {
            throw invalid("code must be an integer");
        }
        String message = optionalText(root, "message", MAX_MESSAGE_LENGTH, true);
        String property = optionalText(root, "property", MAX_PROPERTY_LENGTH, false);
        if (property != null && !PROPERTY_IDENTIFIER.matcher(property).matches()) {
            throw invalid("property must be a property identifier");
        }
        return new ShadowMessage(ShadowMessage.Method.ACK, version.asLong(), code.intValue(), message, property);
    }

    /** 可选字符串字段：缺省或 null 返回 null；非字符串、不允许为空时为空、超长或含 NUL 时抛 INVALID_SHADOW。 */
    private static String optionalText(JsonNode root, String field, int maxLength, boolean allowEmpty) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw invalid(field + " must be a string");
        }
        String text = node.asText();
        if (!allowEmpty && text.isEmpty()) {
            throw invalid(field + " must not be empty");
        }
        if (text.codePointCount(0, text.length()) > maxLength) {
            throw invalid(field + " longer than " + maxLength + " characters");
        }
        if (text.indexOf(NUL) >= 0) {
            throw invalid(field + " contains NUL");
        }
        return text;
    }

    private static DecodeException invalid(String why) {
        return new DecodeException(DeadReason.INVALID_SHADOW, why);
    }
}
