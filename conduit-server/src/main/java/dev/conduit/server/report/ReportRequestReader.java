package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.report.ReportParams.AlarmSummaryParams;
import dev.conduit.server.report.ReportParams.DeviceStatusParams;
import dev.conduit.server.report.ReportParams.TelemetryParams;
import dev.conduit.server.web.ApiException;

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
                throw ApiException.badRequest("UNKNOWN_FIELD", null, "params." + name);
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
            throw invalid("params", "notObject");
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
            throw invalid("params.severities", "severitiesNotArray");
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
                throw invalid("params.severities[" + i + "]", "severity");
            }
            out.add(s);
        }
        return out;
    }

    private static TelemetryParams telemetry(JsonNode p) {
        JsonNode pk = p.get("productKey");
        if (pk == null || !pk.isTextual() || pk.asText().isBlank() || pk.asText().length() > MAX_TEXT) {
            throw invalid("params.productKey", "productRequired");
        }
        List<String> devices = texts(p.get("deviceKeys"), "params.deviceKeys", MAX_DEVICES, DEVICE_TEXTS);
        List<String> properties = texts(p.get("properties"), "params.properties", MAX_PROPERTIES, PROPERTY_TEXTS);
        return new TelemetryParams(pk.asText().strip(), devices, properties);
    }

    /**
     * 字符串列表三种错误各自的目录变体（{@code error.INVALID_REPORT_PARAMS.<变体>}）：个数不在 1～max、空白、重复。
     * 「设备」「测点」是需要翻译的片段，按列表拆成不同变体，而不是作为参数传入。
     */
    record TextVariants(String count, String blank, String duplicate) {
    }

    /** 设备 Key 列表的错误变体。 */
    static final TextVariants DEVICE_TEXTS = new TextVariants("deviceCount", "deviceBlank", "deviceDuplicate");
    /** 测点列表的错误变体。 */
    static final TextVariants PROPERTY_TEXTS = new TextVariants("propertyCount", "propertyBlank", "propertyDuplicate");

    /** 1～max 个不重复的非空字符串。 */
    private static List<String> texts(JsonNode node, String path, int max, TextVariants variants) {
        if (node == null || !node.isArray() || node.isEmpty() || node.size() > max) {
            throw invalid(path, variants.count(), max);
        }
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode v = node.get(i);
            if (v == null || !v.isTextual() || v.asText().isBlank() || v.asText().length() > MAX_TEXT) {
                throw invalid(path + "[" + i + "]", variants.blank());
            }
            String s = v.asText().strip();
            if (!seen.add(s)) {
                throw invalid(path + "[" + i + "]", variants.duplicate(), s);
            }
            out.add(s);
        }
        return out;
    }

    /**
     * 400 {@code INVALID_REPORT_PARAMS}，带 {@code path}。
     *
     * @param variant 目录变体（{@code error.INVALID_REPORT_PARAMS.<变体>}）
     * @param args    句子参数，只放原始值
     */
    static ApiException invalid(String path, String variant, Object... args) {
        return ApiException.badRequest("INVALID_REPORT_PARAMS", variant, args).with("path", path);
    }
}
