package dev.conduit.server.authorization;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 显式范围判断的通用辅助（V0.6-A spec 2.4，由 V0.4-A3 的 {@code BatchAccess} 移出）。用于没有现成 SQL 范围拦截的对象
 * （批量任务、告警规则、仪表盘）与「按另一个权限码过滤」的查询：
 * <ul>
 *   <li>范围是项目或站点：在该项目（或该站点）上持有权限即可（租户级绑定覆盖一切）；</li>
 *   <li>范围是全租户（项目为空）：须在租户级持有；</li>
 *   <li>非 {@code .read} 权限在只读授权模式下不成立。</li>
 * </ul>
 * 未设置授权上下文（shadow 授权模式或后台线程）时一律放行，由 SecurityConfig 的旧路径矩阵判定。
 */
public final class ScopeAccess {

    private ScopeAccess() {
    }

    /**
     * 授权范围是否在给定项目 / 站点上持有权限。
     *
     * @param scope      调用者的授权快照；null 表示 shadow 模式，直接放行
     * @param permission 权限码；非 {@code .read} 权限在只读模式下不成立
     * @param projectId  范围项目；null 表示全租户（须租户级持有）
     * @param siteId     范围站点；可为 null（只看项目级与租户级绑定）
     */
    public static boolean allows(AuthorizedScope scope, String permission, Long projectId, Long siteId) {
        if (scope == null) {
            return true;
        }
        if (!permission.endsWith(".read") && !scope.writable()) {
            return false;
        }
        if (projectId == null) {
            return scope.tenantPermission(permission);
        }
        return scope.permissionsAt(projectId, siteId).contains(permission);
    }

    /** 当前请求的授权上下文是否在给定项目 / 站点上持有权限（shadow 模式为 true）。 */
    public static boolean allows(String permission, Long projectId, Long siteId) {
        AuthorizationContext.State state = AuthorizationContext.current();
        return allows(state == null ? null : state.scope(), permission, projectId, siteId);
    }

    /**
     * 持有某权限的项目 id 与站点 id（只看项目 / 站点级绑定），供 SQL 列表按范围过滤：对象的项目在前者中，
     * 或站点在后者中即可见。租户级持有时调用方不应再过滤（此时结果可能为空）。
     */
    public static Grants grants(AuthorizedScope scope, String permission) {
        Set<Long> projects = new HashSet<>();
        Set<Long> sites = new HashSet<>();
        for (AuthorizedScope.Grant g : scope.grants()) {
            if (!g.permissions().contains(permission)) {
                continue;
            }
            if ("PROJECT".equals(g.scope()) && g.project() != null) {
                projects.add(g.project());
            } else if ("SITE".equals(g.scope()) && g.site() != null) {
                sites.add(g.site());
            }
        }
        return new Grants(Set.copyOf(projects), Set.copyOf(sites));
    }

    /** 持有某权限的项目 id 与站点 id。 */
    public record Grants(Set<Long> projects, Set<Long> sites) {
        /** 两者都为空：没有任何项目 / 站点级持有。 */
        public boolean empty() {
            return projects.isEmpty() && sites.isEmpty();
        }
    }

    /**
     * 以另一个权限码临时替换当前线程的授权上下文执行（SQL 范围拦截器按该权限过滤设备 / 组织表），结束后（含异常）恢复原权限码。
     * 未设置授权上下文（shadow 模式或后台线程）时直接执行。
     */
    public static <T> T withPermission(String permission, Supplier<T> action) {
        AuthorizationContext.State state = AuthorizationContext.current();
        if (state == null) {
            return action.get();
        }
        AuthorizationContext.set(state.scope(), permission);
        try {
            return action.get();
        } finally {
            AuthorizationContext.set(state.scope(), state.permission());
        }
    }
}
