package dev.conduit.server.authorization;

import java.util.*;

/**
 * 稳定权限词汇与不可修改的内置角色。内置角色的权限只以本类为准（数据库只存自定义角色的权限行）。
 * 批量任务（V0.4-A3）：batch.read 随只读集合给所有内置角色；batch.manage 只给 TENANT_OWNER、TENANT_ADMIN、PROJECT_ADMIN
 * （批量操作影响面大，OPERATOR 只能看）。
 * 告警与规则（V0.5-B）：alarm.read 随只读集合给所有内置角色；alarm.ack 给 OPERATOR 及以上；rule.manage 给 PROJECT_ADMIN 及以上。
 * 仪表盘（V0.6-A）：dashboard.read 随只读集合给所有内置角色；dashboard.manage 给 PROJECT_ADMIN 及以上（OPERATOR 与 VIEWER 没有）。
 * 报表计划（V0.6-C）：report.read 随只读集合给所有内置角色；report.manage 给 PROJECT_ADMIN 及以上（OPERATOR 与 VIEWER 没有）；
 * 写操作与下载另要求报表类型的数据权限（alarm.read / device.read / telemetry.history.read），在报表服务内判断。
 * API 密钥（V0.7-A）：apikey.manage（查看与吊销本租户全部密钥）只随 ALL 给 TENANT_OWNER、TENANT_ADMIN，且网关要求租户级持有；
 * 为自己创建密钥不需要权限点（/api/v1/me/api-keys）。
 * 数据推送（V0.7-B）：push.manage（查看与管理全部推送）同样只给 TENANT_OWNER、TENANT_ADMIN 且要求租户级持有：配置推送等于把数据发到外部。
 * 配置导入导出（V0.7-C）：config.transfer 只给 TENANT_OWNER、TENANT_ADMIN 且要求租户级持有；项目管理员不开放（2026-12-25 所有者
 * 决定：导入会改动整个租户的产品与规则）。所选内容另须有各自的查看或管理权限。
 */
public final class PermissionCatalog {
    public static final Set<String> ALL = Set.of("tenant.read", "tenant.manage", "member.read", "member.manage",
            "role.manage", "customer.read", "customer.manage", "project.read", "project.manage", "project.member.manage",
            "site.read", "site.manage", "asset.read", "asset.manage", "product.read", "product.manage",
            "device.read", "device.manage", "device.secret.rotate", "device.command", "telemetry.latest.read",
            "telemetry.history.read", "telemetry.replay", "audit.read", "audit.export", "batch.read", "batch.manage",
            "alarm.read", "alarm.ack", "rule.manage", "dashboard.read", "dashboard.manage", "report.read",
            "report.manage", "apikey.manage", "push.manage", "config.transfer");
    /** 不可变预置角色；scopes 是允许绑定的范围，不代表自动获得这些范围。 */
    public record Builtin(String name, String scopes, Set<String> permissions) { }
    public static final Map<String, Builtin> ROLES;
    static {
        Set<String> read = Set.of("tenant.read", "customer.read", "project.read", "site.read", "asset.read",
                "product.read", "device.read", "telemetry.latest.read", "telemetry.history.read", "batch.read", "alarm.read",
                "dashboard.read", "report.read");
        Set<String> operator = new HashSet<>(read);
        operator.addAll(Set.of("device.manage", "device.secret.rotate", "device.command", "alarm.ack"));
        Set<String> project = new HashSet<>(operator);
        project.addAll(Set.of("project.manage", "site.manage", "asset.manage", "project.member.manage", "batch.manage", "rule.manage",
                "dashboard.manage", "report.manage"));
        Set<String> admin = new HashSet<>(ALL);
        admin.removeAll(Set.of("tenant.manage", "telemetry.replay"));
        ROLES = Map.of("TENANT_OWNER", new Builtin("租户所有者", "TENANT", ALL),
                "TENANT_ADMIN", new Builtin("租户管理员", "TENANT", Set.copyOf(admin)),
                "PROJECT_ADMIN", new Builtin("项目管理员", "PROJECT", Set.copyOf(project)),
                "OPERATOR", new Builtin("运维人员", "PROJECT,SITE", Set.copyOf(operator)),
                "VIEWER", new Builtin("只读成员", "TENANT,PROJECT,SITE", read));
    }
    private PermissionCatalog() { }
}
