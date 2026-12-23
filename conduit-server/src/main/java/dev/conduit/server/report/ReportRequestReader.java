package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.report.ReportParams.AlarmSummaryParams;
import dev.conduit.server.report.ReportParams.DeviceStatusParams;
import dev.conduit.server.report.ReportParams.TelemetryParams;
import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 报表计划请求体的严格读取（V0.6-C spec 9.1）：顶层与 {@code scope} 内只允许 record 声明的字段（复用
 * {@link BatchRequestReader}，同仪表盘），{@code params} 按类型只允许该类型声明的字段，未声明字段一律 400 {@code UNKNOWN_FIELD}。
 * <p>为什么：全局 ObjectMapper 忽略未知字段，{@code severity} 拼成单数会静默变成「全部级别」，{@code scope} 拼错会变成全租户。
 * <p>参数取值错误（类型不符、个数超限、重复、null 元素）为 400 {@code INVALID_REPORT_PARAMS}，带 {@code path}
 * （如 {@code params.deviceKeys[3]}）。产品、设备、测点是否存在由 {@link ReportScheduleService} 查库判断。
 */
public final class ReportRequestReader {

    /** 遥测报表最多设备数。 */
    public static final int MAX_DEVICES = 20;
    /** 遥测报表最多测点数。 */
    public static final int MAX_PROPERTIES = 8;
    /** 参数中字符串的最大长度（设备 Key ≤ 32、测点标识 ≤ 64，留余量只为拒绝明显的垃圾输入）。 */
    private static final int MAX_TEXT = 128;

    /** 各类型允许的参数字段。 */
    private static final Map<ReportType, Set<String>> FIELDS = Map.of(
            ReportType.ALARM_SUMMARY, Set.of("severities"),
            ReportType.DEVICE_STATUS, Set.of(),
            ReportType.TELEMETRY, Set.of("productKey", "deviceKeys", "properties"));

    private ReportRequestReader() {
    }

    /**
     * 检查顶层与 {@code scope} 的字段白名单后把请求体转成给定 record（{@code params} 是 {@link JsonNode}，不在此检查）。
     *
     * @return 请求体缺失或为 JSON null 时为 null
     * @throws ApiException 400 {@code UNKNOWN_FIELD} / {@code INVALID_REQUEST}
     */
    public static <T extends Record> T read(ObjectMapper json, JsonNode body, Class<T> type) {
        return BatchRequestReader.read(json, body, type);
    }

    /**
     * 只检查参数中的未知字段（校验顺序第 1 步）；不是对象时不报错，留给 {@link #params} 报 {@code INVALID_REPORT_PARAMS}。
     *
     * @throws ApiException 400 {@code UNKNOWN_FIELD}
     */
    public static void checkParamFields(ReportType type, JsonNode params) {
        if (params == null || !params.isObject()) {
            return;
        }
        Set<String> allowed = FIELDS.get(type);
        Iterator<String> names = params.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) {
                throw ApiException.legacy(HttpStatus.BAD_REQUEST, "未知字段: params." + name, "UNKNOWN_FIELD");
            }
        }
    }

    /**
     * 按类型读取参数。缺失或 JSON null 视为 {@code {}}。
     *
     * @throws ApiException 400 {@code UNKNOWN_FIELD}（未声明字段）或 {@code INVALID_REPORT_PARAMS}（带 {@code path}）
     */
    public static ReportParams params(ObjectMapper json, ReportType type, JsonNode params) {
        JsonNode p = params == null || params.isNull() || params.isMissingNode() ? json.createObjectNode() : params;
        if (!p.isObject()) {
            throw invalid("params", "params 必须是 JSON 对象");
        }
        checkParamFields(type, p);
        return switch (type) {
            case DEVICE_STATUS -> new DeviceStatusParams();
            case ALARM_SUMMARY -> new AlarmSummaryParams(severities(p.get("severities")));
            case TELEMETRY -> telemetry(p);
        };
    }

    private static Set<Severity> severities(JsonNode node) {
        if (node == null || node.isNull()) {
            return Set.of();
        }
        if (!node.isArray()) {
            throw invalid("params.severities", "severities 必须是数组");
        }
        Set<Severity> out = EnumSet.noneOf(Severity.class);
        for (int i = 0; i < node.size(); i++) {
            JsonNode v = node.get(i);
            Severity s = null;
            if (v != null && v.isTextual()) {
                try {
                    s = Severity.valueOf(v.asText());
                } catch (IllegalArgumentException ignored) {
                    // 落到下方统一报错
                }
            }
            if (s == null) {
                throw invalid("params.severities[" + i + "]", "级别只能是 CRITICAL、MAJOR、MINOR");
            }
            out.add(s);
        }
        return out;
    }

    private static TelemetryParams telemetry(JsonNode p) {
        JsonNode pk = p.get("productKey");
        if (pk == null || !pk.isTextual() || pk.asText().isBlank() || pk.asText().length() > MAX_TEXT) {
            throw invalid("params.productKey", "必须指定产品");
        }
        List<String> devices = texts(p.get("deviceKeys"), "params.deviceKeys", MAX_DEVICES, "设备");
        List<String> properties = texts(p.get("properties"), "params.properties", MAX_PROPERTIES, "测点");
        return new TelemetryParams(pk.asText().strip(), devices, properties);
    }

    /** 1～max 个不重复的非空字符串。 */
    private static List<String> texts(JsonNode node, String path, int max, String what) {
        if (node == null || !node.isArray() || node.isEmpty() || node.size() > max) {
            throw invalid(path, what + "须为 1～" + max + " 个");
        }
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode v = node.get(i);
            if (v == null || !v.isTextual() || v.asText().isBlank() || v.asText().length() > MAX_TEXT) {
                throw invalid(path + "[" + i + "]", what + "不能为空");
            }
            String s = v.asText().strip();
            if (!seen.add(s)) {
                throw invalid(path + "[" + i + "]", what + "重复: " + s);
            }
            out.add(s);
        }
        return out;
    }

    /** 400 {@code INVALID_REPORT_PARAMS}，带 {@code path}。 */
    static ApiException invalid(String path, String detail) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, detail, "INVALID_REPORT_PARAMS").with("path", path);
    }
}
