package dev.conduit.server.transfer;

import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.web.ApiException;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** 可选择导出的几类配置，及各自要求的查看与管理权限（都须租户级持有，不能借导入导出绕过）。 */
public enum ConfigSection {
    ORGANIZATION(List.of("customer.read", "project.read", "site.read", "asset.read"),
            List.of("customer.manage", "project.manage", "site.manage", "asset.manage")),
    ROLES(List.of("role.manage"), List.of("role.manage")),
    PRODUCTS(List.of("product.read"), List.of("product.manage")),
    ALARM_RULES(List.of("alarm.read"), List.of("rule.manage")),
    DASHBOARDS(List.of("dashboard.read"), List.of("dashboard.manage")),
    REPORT_SCHEDULES(List.of("report.read"), List.of("report.manage"));

    private final List<String> read;
    private final List<String> manage;

    ConfigSection(List<String> read, List<String> manage) {
        this.read = read;
        this.manage = manage;
    }

    /**
     * 解析逗号分隔的参数；为空表示全部，此时 API 密钥自动略去角色。
     *
     * @throws ApiException 400 {@code INVALID_REQUEST}（不认识的类型）
     */
    static Set<ConfigSection> parse(String raw, boolean apiKey) {
        if (raw == null || raw.isBlank()) {
            Set<ConfigSection> all = EnumSet.allOf(ConfigSection.class);
            if (apiKey) {
                all.remove(ROLES);
            }
            return all;
        }
        Set<ConfigSection> out = EnumSet.noneOf(ConfigSection.class);
        for (String s : raw.split(",")) {
            out.add(Arrays.stream(values()).filter(v -> v.name().equals(s.strip())).findFirst()
                    .orElseThrow(() -> ApiException.badRequest("INVALID_REQUEST", "configSection",
                            Arrays.stream(values()).map(Enum::name).toList())));
        }
        return out;
    }

    /** 文件里实际带了哪几类。 */
    static Set<ConfigSection> of(ConfigFile f) {
        Set<ConfigSection> out = EnumSet.noneOf(ConfigSection.class);
        if (any(f.customers()) || any(f.projects()) || any(f.sites()) || any(f.assets())) {
            out.add(ORGANIZATION);
        }
        if (any(f.roles())) {
            out.add(ROLES);
        }
        if (any(f.products())) {
            out.add(PRODUCTS);
        }
        if (any(f.alarmRules())) {
            out.add(ALARM_RULES);
        }
        if (any(f.dashboards())) {
            out.add(DASHBOARDS);
        }
        if (any(f.reportSchedules())) {
            out.add(REPORT_SCHEDULES);
        }
        return out;
    }

    private static boolean any(List<?> items) {
        return items != null && !items.isEmpty();
    }

    /**
     * 检查权限。角色不对 API 密钥开放：密钥本来就不能管理权限，否则泄露的密钥可以借导入扩权。
     *
     * @throws ApiException 403 {@code API_KEY_PATH_NOT_ALLOWED} / {@code CONFIG_SECTION_FORBIDDEN}（带缺少的权限码）
     */
    static void require(Set<ConfigSection> sections, boolean write, boolean apiKey) {
        if (apiKey && sections.contains(ROLES)) {
            throw ApiException.forbidden("API_KEY_PATH_NOT_ALLOWED", "configRoles");
        }
        if (AuthorizationContext.current() == null) {
            return;
        }
        List<String> missing = sections.stream().flatMap(s -> (write ? s.manage : s.read).stream())
                .filter(p -> !ScopeAccess.allows(p, null, null)).toList();
        if (!missing.isEmpty()) {
            throw ApiException.forbidden("CONFIG_SECTION_FORBIDDEN", null, missing);
        }
    }
}
