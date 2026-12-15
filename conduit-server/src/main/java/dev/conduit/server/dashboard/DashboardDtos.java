package dev.conduit.server.dashboard;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.Set;

/**
 * 仪表盘接口的请求与视图（V0.6-A spec 5.4）。请求体经 {@link DashboardRequestReader} 严格读取：顶层与 {@code scope}
 * 内只允许这里声明的字段，未声明字段 400 {@code UNKNOWN_FIELD}。
 */
public final class DashboardDtos {

    private DashboardDtos() {
    }

    /**
     * 请求中的范围：{@code {"type":"TENANT"}}、{@code {"projectCode"}} 或 {@code {"siteCode"}}（{@code type} 可选，给了须与编码一致），
     * 项目与站点至多一个。创建时不给 = 全租户；修改时必填（见 {@link DashboardService#fields}）。资产不能作为范围。
     *
     * @param type {@code TENANT} / {@code PROJECT} / {@code SITE}，可省略
     */
    public record ScopeRequest(String type, String projectCode, String siteCode) {
    }

    /** 创建：{@code layout} 缺省为空板（设置取缺省值）。 */
    public record CreateDashboardRequest(String name, String description, ScopeRequest scope, JsonNode layout) {
    }

    /**
     * 修改（整体替换）：不给 {@code description} 即清除说明；{@code scope}、{@code layout} 与 {@code expectedVersion} 必填
     * （全租户写 {@code {"type":"TENANT"}}，漏传范围 400，不会静默改成全租户）。
     */
    public record UpdateDashboardRequest(String name, String description, ScopeRequest scope, JsonNode layout,
                                         Integer expectedVersion) {
    }

    /** 复制：{@code name} 缺省为「原名 副本」（重名追加序号）。 */
    public record CopyDashboardRequest(String name) {
    }

    /**
     * 范围视图。
     *
     * @param type {@code TENANT} / {@code PROJECT} / {@code SITE}
     * @param code 项目或站点编码；{@code TENANT} 为 null
     * @param name 项目或站点名称；{@code TENANT} 为 null
     */
    public record ScopeView(String type, String code, String name) {
    }

    /**
     * 仪表盘视图。
     *
     * @param widgetCount 组件数
     * @param permissions 调用者在仪表盘范围上持有的 {@code dashboard.*} 权限（enforce）；shadow 模式为 null
     * @param layout      规范化后的布局；列表中为 null
     */
    public record DashboardView(long id, String name, String description, ScopeView scope, int widgetCount, int version,
                                String createdByName, String updatedByName, OffsetDateTime createdAt,
                                OffsetDateTime updatedAt, Set<String> permissions, JsonNode layout) {
    }
}
