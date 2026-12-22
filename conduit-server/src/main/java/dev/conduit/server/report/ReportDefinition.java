package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 入队时冻结的报表定义（{@code report_run.definition}，V0.6-C spec 5.1）：名称、类型、参数、范围、时区、频率。
 * 重试与邮件标题以快照为准，与入队时一致；负责人与收件人不在快照里，执行时从计划行实时读取。
 * 范围存 id 与编码：生成时按编码在负责人的数据权限下重新解析，解析出的 id 与快照不同即视为范围已变（Task 6）。
 *
 * @param name      计划名称
 * @param type      报表类型
 * @param params    类型参数（原样快照）
 * @param scope     范围快照
 * @param timezone  计划时区（IANA 名称）
 * @param frequency 频率
 */
public record ReportDefinition(String name, ReportType type, JsonNode params, ScopeSnapshot scope, String timezone,
                               ReportFrequency frequency) {

    /** 范围类型：全租户。 */
    public static final String SCOPE_TENANT = "TENANT";
    /** 范围类型：项目。 */
    public static final String SCOPE_PROJECT = "PROJECT";
    /** 范围类型：站点。 */
    public static final String SCOPE_SITE = "SITE";

    /**
     * 范围快照。
     *
     * @param type TENANT / PROJECT / SITE
     * @param id   项目或站点 id；TENANT 为 null
     * @param code 项目或站点编码；TENANT 为 null
     * @param name 项目或站点名称；TENANT 为 null
     */
    public record ScopeSnapshot(String type, Long id, String code, String name) {

        /** 全租户范围。 */
        public static ScopeSnapshot tenant() {
            return new ScopeSnapshot(SCOPE_TENANT, null, null, null);
        }
    }

    /**
     * 由计划行与其范围快照构造定义（入队时调用）。
     *
     * @param s     计划行
     * @param scope 计划当前的范围快照
     */
    public static ReportDefinition of(ReportSchedule s, ScopeSnapshot scope) {
        return new ReportDefinition(s.getName(), s.getType(), s.getParams(), scope, s.getTimezone(),
                s.getFrequency());
    }

    /** 转为写入 {@code report_run.definition} 的 JSON；范围四个字段总是写出（TENANT 时后三项为 null）。 */
    public JsonNode toJson(ObjectMapper json) {
        ObjectNode root = json.createObjectNode();
        root.put("name", name);
        root.put("type", type == null ? null : type.name());
        root.set("params", params == null ? json.createObjectNode() : params);
        ObjectNode sc = root.putObject("scope");
        sc.put("type", scope.type());
        if (scope.id() == null) {
            sc.putNull("id");
        } else {
            sc.put("id", scope.id());
        }
        sc.put("code", scope.code());
        sc.put("name", scope.name());
        root.put("timezone", timezone);
        root.put("frequency", frequency == null ? null : frequency.name());
        return root;
    }

    /**
     * 从 {@code report_run.definition} 读回。
     *
     * @throws IllegalArgumentException 缺少必填字段（type、frequency、timezone、scope.type）或类型 / 频率不认识
     */
    public static ReportDefinition fromJson(ObjectMapper json, JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("报表定义快照不是对象");
        }
        JsonNode sc = node.path("scope");
        ScopeSnapshot scope = new ScopeSnapshot(text(sc, "type"),
                sc.hasNonNull("id") ? sc.get("id").asLong() : null, text(sc, "code"), text(sc, "name"));
        if (scope.type() == null) {
            throw new IllegalArgumentException("报表定义快照缺少范围类型");
        }
        JsonNode params = node.get("params");
        return new ReportDefinition(text(node, "name"), ReportType.valueOf(required(node, "type")),
                params == null || params instanceof NullNode ? json.createObjectNode() : params, scope,
                required(node, "timezone"), ReportFrequency.valueOf(required(node, "frequency")));
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String required(JsonNode node, String field) {
        String v = text(node, field);
        if (v == null) {
            throw new IllegalArgumentException("报表定义快照缺少 " + field);
        }
        return v;
    }
}
