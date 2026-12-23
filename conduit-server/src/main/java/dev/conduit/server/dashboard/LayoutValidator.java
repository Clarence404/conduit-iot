package dev.conduit.server.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 仪表盘布局 JSON 的严格校验（V0.6-A spec 5.2、5.3）：纯函数，不查库，<b>只校验结构与格式</b>，不校验设备、属性、
 * 组织对象是否存在或可见（它们之后也可能被删除或撤权，统一在取数时处理）。
 * <p>为什么按 {@link JsonNode} 逐层走而不反序列化成 POJO：反序列化会把 {@code "6"} 宽松转成 6、把 1.5 截断，
 * 全局 ObjectMapper 还忽略未知字段；逐层走才能拒绝这些输入并报出确切的 JSON 路径（如 {@code widgets[3].config.properties}）。
 * 数值字段只接受整数节点（{@link JsonNode#isIntegralNumber()}），字符串、小数（含 {@code 1.0}）、null 一律 400。
 * <p>错误一律 400 {@link ApiException}，{@code code} 为 {@code INVALID_LAYOUT} / {@code LAYOUT_TOO_LARGE} /
 * {@code TOO_MANY_WIDGETS} / {@code LAYOUT_OVERLAP}，并带属性 {@code path}（根节点为 {@code $}）。
 * <p><b>可选字段</b>显式给 null 与不给相同，规范化结果中删除该键（缺省值照常补齐）；另外 {@code unit: ""} 与
 * {@code severities: []} 同样视为未给（分别表示取物模型单位、全部级别）。必填字段给 null 仍是 400。
 * 判断顺序：大小 → 顶层结构 → 组件数 → 逐个组件（字段、网格、config）→ 越界与重叠 → 补齐缺省值后再判一次大小。
 */
public final class LayoutValidator {

    /** 每个仪表盘最多组件数。 */
    public static final int MAX_WIDGETS = 30;
    /** 布局上限（字节，按 PostgreSQL jsonb 文本形式计，与数据库 check 同口径）。 */
    public static final int MAX_BYTES = 262144;
    /** 网格列数。 */
    public static final int COLUMNS = 24;

    private static final int MAX_X = COLUMNS - 1;
    private static final int MIN_W = 2;
    private static final int MAX_Y = 199;
    private static final int MIN_H = 2;
    private static final int MAX_H = 24;
    private static final int MAX_TITLE = 64;
    private static final int MAX_LABEL = 64;
    private static final int MAX_TEXT = 2000;
    private static final int MAX_UNIT = 16;
    private static final int MAX_DECIMALS = 6;
    /** deviceKey / productKey 长度上限（同表列 varchar(32)）。 */
    private static final int MAX_KEY = 32;
    private static final int MAX_SERIES = 8;
    private static final int MAX_BAR_DEVICES = 20;
    private static final int MAX_TABLE_PROPERTIES = 6;
    private static final int MAX_TABLE_LIMIT = 50;
    private static final int DEFAULT_TABLE_LIMIT = 20;
    private static final int MAX_ALARM_LIMIT = 20;
    private static final int DEFAULT_ALARM_LIMIT = 10;
    private static final long MIN_SPAN_MS = 60_000L;
    private static final long MAX_SPAN_MS = 30L * 86_400_000L;

    private static final Pattern WIDGET_ID = Pattern.compile("^[A-Za-z0-9_-]{1,32}$");
    /** 属性标识（同物模型）。 */
    private static final Pattern IDENTIFIER = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,63}$");
    /** productKey：1～32 个 ASCII 字母、数字与 {@code _.-}（平台生成的产品 Key 都满足）。 */
    private static final Pattern PRODUCT_KEY = Pattern.compile("^[A-Za-z0-9_.-]{1," + MAX_KEY + "}$");
    /** 组织编码（同组织接口）。 */
    private static final Pattern ORG_CODE = Pattern.compile("^[a-z][a-z0-9-]{1,31}$");

    private static final Set<String> TOP_FIELDS = Set.of("schema", "settings", "widgets");
    private static final Set<String> SETTINGS_FIELDS = Set.of("timeRange", "refresh");
    private static final Set<String> PRESETS = Set.of("1h", "6h", "24h", "7d", "30d");
    private static final Set<String> REFRESH = Set.of("off", "10s", "30s", "1m", "5m");
    private static final Set<String> WIDGET_FIELDS = Set.of("id", "type", "title", "x", "y", "w", "h", "config");
    private static final Set<String> THRESHOLD_FIELDS = Set.of("warning", "critical", "direction");
    private static final Set<String> DIRECTIONS = Set.of("ABOVE", "BELOW");
    private static final Set<String> SORTS = Set.of("NONE", "DESC", "ASC");
    private static final Set<String> SEVERITIES = Set.of("CRITICAL", "MAJOR", "MINOR");
    private static final Set<String> SCOPE_TYPES = Set.of("TENANT", "PROJECT", "SITE", "ASSET");
    private static final Set<String> SCOPE_FIELDS = Set.of("type", "code");
    private static final Set<String> SERIES_FIELDS = Set.of("deviceKey", "property", "label");

    /** 各组件类型允许的 config 字段（未列出的即未知字段）。 */
    private static final Map<String, Set<String>> CONFIG_FIELDS = Map.of(
            "VALUE", Set.of("deviceKey", "property", "unit", "decimals", "thresholds"),
            "GAUGE", Set.of("deviceKey", "property", "min", "max", "unit", "decimals", "thresholds"),
            "LINE", Set.of("series"),
            "BAR", Set.of("property", "deviceKeys", "unit", "decimals", "sort"),
            "DEVICE_STATUS", Set.of("scope"),
            "DEVICE_TABLE", Set.of("scope", "productKey", "properties", "limit"),
            "ALARM_LIST", Set.of("scope", "severities", "limit"),
            "TEXT", Set.of("text"));

    private LayoutValidator() {
    }

    /**
     * 校验布局并返回补齐缺省值后的副本（输入不被修改）：缺省 {@code schema} 1、{@code settings.timeRange}
     * {@code {"preset":"24h"}}、{@code settings.refresh} {@code "30s"}，DEVICE_TABLE {@code limit} 20、ALARM_LIST {@code limit} 10。
     *
     * @param layout 请求体中的布局；null 视为缺失
     * @return 规范化后的布局，可直接存库
     * @throws ApiException 400，code 与 path 见类注释
     */
    public static JsonNode validate(JsonNode layout) {
        if (layout == null || layout.isMissingNode() || layout.isNull()) {
            throw invalid("$", "布局不能为空");
        }
        requireWithinSize(layout);
        if (!layout.isObject()) {
            throw invalid("$", "布局必须是 JSON 对象");
        }
        ObjectNode root = (ObjectNode) layout.deepCopy();
        rejectUnknown(root, TOP_FIELDS, "");
        stripNulls(root, "schema", "settings");

        if (root.has("schema")) {
            JsonNode schema = root.get("schema");
            if (!schema.isIntegralNumber() || !schema.canConvertToInt() || schema.intValue() != 1) {
                throw invalid("schema", "schema 只能是 1");
            }
        } else {
            root.put("schema", 1);
        }
        validateSettings(root);

        JsonNode widgets = root.get("widgets");
        if (widgets == null || !widgets.isArray()) {
            throw invalid("widgets", "widgets 必须是数组");
        }
        if (widgets.size() > MAX_WIDGETS) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "组件不能超过 " + MAX_WIDGETS + " 个", "TOO_MANY_WIDGETS")
                    .with("path", "widgets");
        }
        Set<String> ids = new HashSet<>();
        int[][] boxes = new int[widgets.size()][];
        for (int i = 0; i < widgets.size(); i++) {
            String path = "widgets[" + i + "]";
            JsonNode w = widgets.get(i);
            if (!w.isObject()) {
                throw invalid(path, "组件必须是 JSON 对象");
            }
            boxes[i] = validateWidget((ObjectNode) w, path, ids);
        }
        checkGrid(boxes);
        // 补齐缺省值会让布局略微变大：入口处恰在上限以内的布局补齐后可能超限，存库前再判一次，避免撞上数据库 check
        requireWithinSize(root);
        return root;
    }

    /** 空布局：schema 1、缺省设置、没有组件。每次返回新对象。 */
    public static JsonNode emptyLayout() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("schema", 1);
        ObjectNode settings = root.putObject("settings");
        settings.putObject("timeRange").put("preset", "24h");
        settings.put("refresh", "30s");
        root.putArray("widgets");
        return root;
    }

    /** 布局中的组件数；没有 widgets 数组时为 0（用于列表视图与日志，不做校验）。 */
    public static int widgetCount(JsonNode layout) {
        JsonNode widgets = layout == null ? null : layout.get("widgets");
        return widgets != null && widgets.isArray() ? widgets.size() : 0;
    }

    /**
     * 按 PostgreSQL {@code jsonb::text} 的形式计字节：紧凑 JSON 的 UTF-8 字节数，加上每个对象字段冒号后与每个逗号后的一个空格
     * （jsonb 输出为 {@code {"a": [1, 2]}}）。与数据库 check {@code octet_length(layout::text)} 同口径，
     * 服务端放行的布局不会再撞上 check 变成 500（数值写法的规范化差异只有几个字节，可忽略）。
     */
    static int jsonbTextBytes(JsonNode node) {
        long bytes = node.toString().getBytes(StandardCharsets.UTF_8).length + separatorSpaces(node);
        return (int) Math.min(bytes, Integer.MAX_VALUE);
    }

    /** 按 {@link #jsonbTextBytes} 判断是否超过 {@link #MAX_BYTES}，超过抛 400 {@code LAYOUT_TOO_LARGE}（path {@code $}）。 */
    static void requireWithinSize(JsonNode layout) {
        if (jsonbTextBytes(layout) > MAX_BYTES) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "布局超过 256 KiB", "LAYOUT_TOO_LARGE").with("path", "$");
        }
    }

    /** jsonb 文本比紧凑 JSON 多出的空格数：对象每个字段一个（冒号后），容器每个逗号一个。 */
    private static long separatorSpaces(JsonNode node) {
        if (!node.isContainerNode() || node.isEmpty()) {
            return 0;
        }
        long spaces = node.size() - 1L;
        if (node.isObject()) {
            spaces += node.size();
        }
        for (JsonNode child : node) {
            spaces += separatorSpaces(child);
        }
        return spaces;
    }

    /** settings 可缺省；有时只允许 timeRange / refresh，缺的补缺省值。 */
    private static void validateSettings(ObjectNode root) {
        ObjectNode settings;
        if (root.has("settings")) {
            JsonNode s = root.get("settings");
            if (!s.isObject()) {
                throw invalid("settings", "settings 必须是 JSON 对象");
            }
            settings = (ObjectNode) s;
            rejectUnknown(settings, SETTINGS_FIELDS, "settings.");
            stripNulls(settings, "timeRange", "refresh");
        } else {
            settings = root.putObject("settings");
        }
        if (settings.has("timeRange")) {
            validateTimeRange(settings.get("timeRange"));
        } else {
            settings.putObject("timeRange").put("preset", "24h");
        }
        if (settings.has("refresh")) {
            JsonNode r = settings.get("refresh");
            if (!r.isTextual() || !REFRESH.contains(r.textValue())) {
                throw invalid("settings.refresh", "refresh 只能是 off、10s、30s、1m、5m");
            }
        } else {
            settings.put("refresh", "30s");
        }
    }

    /** timeRange：{@code {"preset"}} 或 {@code {"from","to"}}（毫秒，跨度 1 分钟～30 天，与历史接口一致），两种形式不能混用。 */
    private static void validateTimeRange(JsonNode tr) {
        String path = "settings.timeRange";
        if (!tr.isObject()) {
            throw invalid(path, "timeRange 必须是 JSON 对象");
        }
        if (tr.has("preset")) {
            rejectUnknown(tr, Set.of("preset"), path + ".");
            JsonNode p = tr.get("preset");
            if (!p.isTextual() || !PRESETS.contains(p.textValue())) {
                throw invalid(path + ".preset", "时间范围预设只能是 1h、6h、24h、7d、30d");
            }
            return;
        }
        rejectUnknown(tr, Set.of("from", "to"), path + ".");
        long from = requireLong(tr, "from", path + ".from");
        long to = requireLong(tr, "to", path + ".to");
        long span = to - from;
        if (from < 0 || span < MIN_SPAN_MS || span > MAX_SPAN_MS) {
            throw invalid(path, "自定义时间范围的跨度须在 1 分钟～30 天之间");
        }
    }

    /**
     * 校验一个组件的公共字段与 config，补齐 config 的缺省值。
     *
     * @return 网格位置 {x, y, w, h}，供越界与重叠检查
     */
    private static int[] validateWidget(ObjectNode w, String path, Set<String> ids) {
        rejectUnknown(w, WIDGET_FIELDS, path + ".");
        stripNulls(w, "title");
        String id = requireText(w, "id", path + ".id");
        if (!WIDGET_ID.matcher(id).matches()) {
            throw invalid(path + ".id", "组件 id 须为 1～32 位字母、数字、下划线或连字符");
        }
        if (!ids.add(id)) {
            throw invalid(path + ".id", "组件 id 重复：" + id);
        }
        String type = requireText(w, "type", path + ".type");
        Set<String> allowed = CONFIG_FIELDS.get(type);
        if (allowed == null) {
            throw invalid(path + ".type", "未知的组件类型");
        }
        JsonNode title = w.get("title");
        if (title != null && (!title.isTextual() || length(title.textValue()) > MAX_TITLE)) {
            throw invalid(path + ".title", "标题须为不超过 " + MAX_TITLE + " 字的文本");
        }
        int x = requireInt(w, "x", path + ".x", 0, MAX_X);
        int y = requireInt(w, "y", path + ".y", 0, MAX_Y);
        int width = requireInt(w, "w", path + ".w", MIN_W, COLUMNS);
        int height = requireInt(w, "h", path + ".h", MIN_H, MAX_H);

        JsonNode config = w.get("config");
        String cp = path + ".config";
        if (config == null || !config.isObject()) {
            throw invalid(cp, "config 必须是 JSON 对象");
        }
        ObjectNode c = (ObjectNode) config;
        rejectUnknown(c, allowed, cp + ".");
        stripNulls(c, "unit", "decimals", "thresholds", "limit", "severities");
        switch (type) {
            case "VALUE" -> {
                requireKey(c, "deviceKey", cp);
                requireIdentifier(c, "property", cp);
                optionalDisplay(c, cp);
                optionalThresholds(c, cp);
            }
            case "GAUGE" -> {
                requireKey(c, "deviceKey", cp);
                requireIdentifier(c, "property", cp);
                double min = requireNumber(c, "min", cp + ".min");
                double max = requireNumber(c, "max", cp + ".max");
                if (!(min < max)) {
                    throw invalid(cp + ".max", "量程上限须大于下限");
                }
                optionalDisplay(c, cp);
                optionalThresholds(c, cp);
            }
            case "LINE" -> validateSeries(c, cp);
            case "BAR" -> {
                requireIdentifier(c, "property", cp);
                JsonNode keys = requireArray(c, "deviceKeys", cp + ".deviceKeys", 1, MAX_BAR_DEVICES);
                Set<String> seen = new HashSet<>();
                for (int i = 0; i < keys.size(); i++) {
                    String ip = cp + ".deviceKeys[" + i + "]";
                    String key = keyValue(keys.get(i), ip);
                    if (!seen.add(key)) {
                        throw invalid(ip, "设备重复：" + key);
                    }
                }
                requireEnum(c, "sort", cp + ".sort", SORTS);
                optionalDisplay(c, cp);
            }
            case "DEVICE_STATUS" -> validateScope(c, cp);
            case "DEVICE_TABLE" -> {
                validateScope(c, cp);
                requireProductKey(c, "productKey", cp);
                JsonNode props = requireArray(c, "properties", cp + ".properties", 0, MAX_TABLE_PROPERTIES);
                identifierList(props, cp + ".properties");
                limit(c, cp, MAX_TABLE_LIMIT, DEFAULT_TABLE_LIMIT);
            }
            case "ALARM_LIST" -> {
                validateScope(c, cp);
                JsonNode sevNode = c.get("severities");
                if (sevNode != null && sevNode.isArray() && sevNode.isEmpty()) {
                    c.remove("severities"); // 空数组 = 全部级别，与不给相同
                } else if (sevNode != null) {
                    JsonNode sev = requireArray(c, "severities", cp + ".severities", 0, SEVERITIES.size());
                    Set<String> seen = new HashSet<>();
                    for (int i = 0; i < sev.size(); i++) {
                        JsonNode s = sev.get(i);
                        String ip = cp + ".severities[" + i + "]";
                        if (!s.isTextual() || !SEVERITIES.contains(s.textValue()) || !seen.add(s.textValue())) {
                            throw invalid(ip, "告警级别只能是 CRITICAL、MAJOR、MINOR，且不能重复");
                        }
                    }
                }
                limit(c, cp, MAX_ALARM_LIMIT, DEFAULT_ALARM_LIMIT);
            }
            case "TEXT" -> {
                String text = requireText(c, "text", cp + ".text");
                if (length(text) > MAX_TEXT) {
                    throw invalid(cp + ".text", "文本不能超过 " + MAX_TEXT + " 字");
                }
            }
            default -> throw new IllegalStateException("未登记校验的组件类型：" + type);
        }
        return new int[]{x, y, width, height};
    }

    /** LINE 的 series：1～8 条，每条 {deviceKey, property, label?}。 */
    private static void validateSeries(ObjectNode c, String cp) {
        JsonNode series = requireArray(c, "series", cp + ".series", 1, MAX_SERIES);
        for (int i = 0; i < series.size(); i++) {
            String sp = cp + ".series[" + i + "]";
            JsonNode s = series.get(i);
            if (!s.isObject()) {
                throw invalid(sp, "序列必须是 JSON 对象");
            }
            rejectUnknown(s, SERIES_FIELDS, sp + ".");
            stripNulls((ObjectNode) s, "label");
            requireKey(s, "deviceKey", sp);
            requireIdentifier(s, "property", sp);
            JsonNode label = s.get("label");
            if (label != null && (!label.isTextual() || length(label.textValue()) > MAX_LABEL)) {
                throw invalid(sp + ".label", "序列名称须为不超过 " + MAX_LABEL + " 字的文本");
            }
        }
    }

    /** scope：{@code {"type": TENANT|PROJECT|SITE|ASSET, "code"}}，TENANT 不带 code，其余必须带合法组织编码。 */
    private static void validateScope(ObjectNode c, String cp) {
        String sp = cp + ".scope";
        JsonNode scope = c.get("scope");
        if (scope == null || !scope.isObject()) {
            throw invalid(sp, "scope 必须是 JSON 对象");
        }
        rejectUnknown(scope, SCOPE_FIELDS, sp + ".");
        stripNulls((ObjectNode) scope, "code");
        String type = requireEnum(scope, "type", sp + ".type", SCOPE_TYPES);
        JsonNode code = scope.get("code");
        if ("TENANT".equals(type)) {
            if (code != null) {
                throw invalid(sp + ".code", "全租户范围不带 code");
            }
            return;
        }
        if (code == null || !code.isTextual() || !ORG_CODE.matcher(code.textValue()).matches()) {
            throw invalid(sp + ".code", "范围编码须为 2～32 位小写字母、数字或连字符，以字母开头");
        }
    }

    /** 可选的 unit（≤ 16 字，同物模型；空串 = 取物模型单位，删除该键）与 decimals（0～6）。 */
    private static void optionalDisplay(ObjectNode c, String cp) {
        JsonNode unit = c.get("unit");
        if (unit != null && unit.isTextual() && unit.textValue().isEmpty()) {
            c.remove("unit");
            unit = null;
        }
        if (unit != null && (!unit.isTextual() || length(unit.textValue()) > MAX_UNIT)) {
            throw invalid(cp + ".unit", "单位须为不超过 " + MAX_UNIT + " 字的文本");
        }
        if (c.has("decimals")) {
            requireInt(c, "decimals", cp + ".decimals", 0, MAX_DECIMALS);
        }
    }

    /** 可选的阈值 {warning?, critical?, direction}：有阈值就必须给方向，且 warning / critical 至少一个，取值为数字。 */
    private static void optionalThresholds(ObjectNode c, String cp) {
        if (!c.has("thresholds")) {
            return;
        }
        String tp = cp + ".thresholds";
        JsonNode t = c.get("thresholds");
        if (!t.isObject()) {
            throw invalid(tp, "thresholds 必须是 JSON 对象");
        }
        rejectUnknown(t, THRESHOLD_FIELDS, tp + ".");
        stripNulls((ObjectNode) t, "warning", "critical");
        if (!t.has("warning") && !t.has("critical")) {
            throw invalid(tp, "阈值须至少给出 warning 或 critical 之一");
        }
        if (t.has("warning")) {
            requireNumber(t, "warning", tp + ".warning");
        }
        if (t.has("critical")) {
            requireNumber(t, "critical", tp + ".critical");
        }
        requireEnum(t, "direction", tp + ".direction", DIRECTIONS);
    }

    /** 可选的 limit：整数且在 1～max，缺省时补 defaultValue。 */
    private static void limit(ObjectNode c, String cp, int max, int defaultValue) {
        if (c.has("limit")) {
            requireInt(c, "limit", cp + ".limit", 1, max);
        } else {
            c.put("limit", defaultValue);
        }
    }

    /** 属性标识列表：每项合法且不重复。 */
    private static void identifierList(JsonNode list, String path) {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            JsonNode p = list.get(i);
            String ip = path + "[" + i + "]";
            if (!p.isTextual() || !IDENTIFIER.matcher(p.textValue()).matches()) {
                throw invalid(ip, "属性标识须以字母开头，只含字母、数字和下划线，最长 64 位");
            }
            if (!seen.add(p.textValue())) {
                throw invalid(ip, "属性重复：" + p.textValue());
            }
        }
    }

    /** 越界（x + w > 24）与两两重叠检查，都报 LAYOUT_OVERLAP，路径为后一个组件。边相接不算重叠。 */
    private static void checkGrid(int[][] boxes) {
        for (int i = 0; i < boxes.length; i++) {
            int[] a = boxes[i];
            if (a[0] + a[2] > COLUMNS) {
                throw overlap(i, "组件超出网格右边界（x + w 不能大于 " + COLUMNS + "）");
            }
            for (int j = 0; j < i; j++) {
                int[] b = boxes[j];
                boolean disjoint = a[0] + a[2] <= b[0] || b[0] + b[2] <= a[0]
                        || a[1] + a[3] <= b[1] || b[1] + b[3] <= a[1];
                if (!disjoint) {
                    throw overlap(i, "组件与 widgets[" + j + "] 重叠");
                }
            }
        }
    }

    private static void rejectUnknown(JsonNode node, Set<String> allowed, String prefix) {
        for (Iterator<String> it = node.fieldNames(); it.hasNext(); ) {
            String name = it.next();
            if (!allowed.contains(name)) {
                throw invalid(prefix + name, "未知字段");
            }
        }
    }

    private static String requireText(JsonNode node, String field, String path) {
        JsonNode v = node.get(field);
        if (v == null || !v.isTextual() || v.textValue().isEmpty()) {
            throw invalid(path, "必须是非空文本");
        }
        return v.textValue();
    }

    private static String requireEnum(JsonNode node, String field, String path, Set<String> values) {
        JsonNode v = node.get(field);
        if (v == null || !v.isTextual() || !values.contains(v.textValue())) {
            throw invalid(path, "取值只能是 " + String.join("、", new TreeSet<>(values)));
        }
        return v.textValue();
    }

    /** 整数字段：只接受整数节点且能放进 int、在 [min, max] 内；字符串、小数、null、缺失都拒绝。 */
    private static int requireInt(JsonNode node, String field, String path, int min, int max) {
        JsonNode v = node.get(field);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToInt() || v.intValue() < min || v.intValue() > max) {
            throw invalid(path, "须为 " + min + "～" + max + " 的整数");
        }
        return v.intValue();
    }

    /** 毫秒时间戳：只接受能放进 long 的整数节点。 */
    private static long requireLong(JsonNode node, String field, String path) {
        JsonNode v = node.get(field);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong()) {
            throw invalid(path, "须为毫秒时间戳（整数）");
        }
        return v.longValue();
    }

    /** 数值字段（阈值、量程）：整数或小数，不接受字符串与 null。 */
    private static double requireNumber(JsonNode node, String field, String path) {
        JsonNode v = node.get(field);
        if (v == null || !v.isNumber() || !Double.isFinite(v.doubleValue())) {
            throw invalid(path, "须为数字");
        }
        return v.doubleValue();
    }

    private static JsonNode requireArray(JsonNode node, String field, String path, int min, int max) {
        JsonNode v = node.get(field);
        if (v == null || !v.isArray() || v.size() < min || v.size() > max) {
            throw invalid(path, "须为 " + min + "～" + max + " 项的数组");
        }
        return v;
    }

    private static void requireKey(JsonNode node, String field, String parent) {
        keyValue(node.get(field), parent + "." + field);
    }

    /**
     * deviceKey：非空、不超过 32 个字符、不含空白与控制字符。与最新值批量接口同口径，不套完整的 {@code DeviceKeyRules}
     * （首字符与 conduit 前缀限制只针对新建，旧 Key 照常可引用）。
     */
    private static String keyValue(JsonNode v, String path) {
        if (v == null || !v.isTextual()) {
            throw invalid(path, "设备 Key 必须是文本");
        }
        String key = v.textValue();
        if (key.isEmpty() || length(key) > MAX_KEY
                || key.codePoints().anyMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                        || Character.isISOControl(cp))) {
            throw invalid(path, "设备 Key 须为 1～" + MAX_KEY + " 个字符，不含空白与控制字符");
        }
        return key;
    }

    private static void requireProductKey(JsonNode node, String field, String parent) {
        JsonNode v = node.get(field);
        if (v == null || !v.isTextual() || !PRODUCT_KEY.matcher(v.textValue()).matches()) {
            throw invalid(parent + "." + field, "须为 1～" + MAX_KEY + " 位字母、数字、下划线、点或连字符");
        }
    }

    /** 可选字段显式给 null 与不给相同：删除这些值为 null 的键（之后按缺失处理，需要时补缺省值）。 */
    private static void stripNulls(ObjectNode node, String... optionalFields) {
        for (String f : optionalFields) {
            JsonNode v = node.get(f);
            if (v != null && v.isNull()) {
                node.remove(f);
            }
        }
    }

    private static void requireIdentifier(JsonNode node, String field, String parent) {
        JsonNode v = node.get(field);
        if (v == null || !v.isTextual() || !IDENTIFIER.matcher(v.textValue()).matches()) {
            throw invalid(parent + "." + field, "属性标识须以字母开头，只含字母、数字和下划线，最长 64 位");
        }
    }

    /** 按字符（码点）计长度，与「字」的口径一致，汉字与表情都算一个。 */
    private static int length(String s) {
        return s.codePointCount(0, s.length());
    }

    private static ApiException invalid(String path, String reason) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, "布局不合法：" + path + " " + reason, "INVALID_LAYOUT")
                .with("path", path);
    }

    private static ApiException overlap(int index, String reason) {
        String path = "widgets[" + index + "]";
        return ApiException.legacy(HttpStatus.BAD_REQUEST, "布局不合法：" + path + " " + reason, "LAYOUT_OVERLAP")
                .with("path", path);
    }
}
