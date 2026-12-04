package dev.conduit.server.ota;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import dev.conduit.server.ota.OtaMessage.Inform;
import dev.conduit.server.ota.OtaMessage.Progress;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;

import java.io.IOException;
import java.util.Set;

/**
 * 设备 OTA 上报（topic {@code up/ota}）的解析与校验，格式见 V0.4-C spec 4.2：
 * {@code {"method":"inform","version"}} 或 {@code {"method":"progress","id","step","percent","code","message"}}。
 * 任何不合法都抛 {@link DecodeException}（{@link DeadReason#INVALID_OTA}），流水线据此进死信、不改变升级与设备。
 * 其他字段忽略；JSON null 视为未提供。含 NUL 的字符串不合法（PostgreSQL 的 text 不能保存）。异常消息只说明哪一项不合法。
 */
public final class OtaMessageParser {

    /** 升级 id 最长字符数（协议约定 1～64）。 */
    static final int MAX_ID_LENGTH = 64;
    /** message 最长字符数（按 Unicode 码点计，与 varchar(256) 一致）。 */
    static final int MAX_MESSAGE_LENGTH = 256;
    /** 合法的进度步骤（大小写敏感）。 */
    static final Set<String> STEPS = Set.of(OtaUpgrade.STEP_DOWNLOADING, OtaUpgrade.STEP_VERIFYING,
            OtaUpgrade.STEP_INSTALLING, OtaUpgrade.STEP_FAILED);

    private static final char NUL = 0;
    private static final ObjectReader READER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .reader();

    private OtaMessageParser() {
    }

    /**
     * 解析 OTA 报文。
     *
     * @throws DecodeException INVALID_OTA：不是 JSON 对象；method 缺失、不是字符串或不是 inform / progress（大小写敏感）；
     *                         inform 的 version 缺失或不满足版本规则；progress 的 id 缺失、不是 1～64 字符的字符串或含 NUL；
     *                         step 缺失或不在 DOWNLOADING / VERIFYING / INSTALLING / FAILED 中；percent 不是 0～100 的整数；
     *                         code 不是 int 范围内的整数，或 step 为 FAILED 时 code 缺失或为 0；message 不是字符串、超过 256 字符或含 NUL
     */
    public static OtaMessage parse(byte[] payload) {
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
            case "inform" -> parseInform(root);
            case "progress" -> parseProgress(root);
            default -> throw invalid("unknown method");
        };
    }

    private static Inform parseInform(JsonNode root) {
        JsonNode version = root.get("version");
        if (version == null || !version.isTextual() || !OtaVersions.valid(version.asText())) {
            throw invalid("version must match the firmware version rule");
        }
        return new Inform(version.asText());
    }

    private static Progress parseProgress(JsonNode root) {
        JsonNode id = root.get("id");
        if (id == null || !id.isTextual() || id.asText().isEmpty() || id.asText().length() > MAX_ID_LENGTH) {
            throw invalid("id must be a string of 1-" + MAX_ID_LENGTH + " characters");
        }
        if (id.asText().indexOf(NUL) >= 0) {
            throw invalid("id contains NUL");
        }
        JsonNode step = root.get("step");
        if (step == null || !step.isTextual() || !STEPS.contains(step.asText())) {
            throw invalid("step must be one of " + STEPS);
        }
        Integer percent = null;
        JsonNode p = root.get("percent");
        if (p != null && !p.isNull()) {
            if (!p.isIntegralNumber() || !p.canConvertToInt() || p.intValue() < 0 || p.intValue() > 100) {
                throw invalid("percent must be an integer of 0-100");
            }
            percent = p.intValue();
        }
        Integer code = null;
        JsonNode c = root.get("code");
        if (c != null && !c.isNull()) {
            if (!c.isIntegralNumber() || !c.canConvertToInt()) {
                throw invalid("code must be an integer");
            }
            code = c.intValue();
        }
        if (OtaUpgrade.STEP_FAILED.equals(step.asText()) && (code == null || code == 0)) {
            throw invalid("code must be non-zero when step is FAILED");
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
        return new Progress(id.asText(), step.asText(), percent, code, message);
    }

    private static DecodeException invalid(String why) {
        return new DecodeException(DeadReason.INVALID_OTA, why);
    }
}
