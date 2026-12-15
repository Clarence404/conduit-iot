package dev.conduit.server.dashboard;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * 仪表盘的范围判断（V0.6-A spec 5.5）。{@code dashboard} 表不在 SQL 范围拦截器名单内，可见性与管理权全部在这里显式判断：
 * 调用者在仪表盘范围上持有权限才可见 / 可管——全租户范围要租户级绑定；项目范围要该项目或租户级绑定；站点范围要该站点、
 * 其所属项目或租户级绑定。因此只有站点授权的用户看不到项目级与全租户仪表盘。
 * <p>未设置授权上下文（shadow 模式）时一律放行，由 SecurityConfig 旧路径矩阵判定（租户管理员可管理，只读用户只能看）。
 */
@Component
public class DashboardAccess {

    /** 查看仪表盘。 */
    public static final String READ = "dashboard.read";
    /** 创建、修改、删除、复制。 */
    public static final String MANAGE = "dashboard.manage";

    private final SiteMapper sites;

    public DashboardAccess(SiteMapper sites) {
        this.sites = sites;
    }

    /**
     * 调用者是否在仪表盘范围上持有权限：站点范围先取站点所属项目，再按（项目, 站点）判断；项目范围按（项目, null）；
     * 全租户按（null, null）。站点已不存在（外键保证不会发生）时不放行。
     */
    public boolean allows(Dashboard d, String permission) {
        if (AuthorizationContext.current() == null) {
            return true;
        }
        if (d.getScopeSiteId() != null) {
            Long project = projectOf(d.getScopeSiteId());
            return project != null && ScopeAccess.allows(permission, project, d.getScopeSiteId());
        }
        return ScopeAccess.allows(permission, d.getScopeProjectId(), null);
    }

    /**
     * 调用者在仪表盘范围上实际持有的 {@code dashboard.*} 权限（视图的 {@code permissions}）；shadow 模式为 null。
     *
     * @param projectId 项目范围的项目，或站点范围的站点所属项目；全租户为 null
     * @param siteId    站点范围的站点；否则为 null
     */
    public Set<String> permissions(Long projectId, Long siteId) {
        if (AuthorizationContext.current() == null) {
            return null;
        }
        Set<String> all = AuthorizationContext.permissions(projectId, siteId);
        return all == null ? Set.of() : all.stream().filter(p -> p.startsWith("dashboard."))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 列表按 {@code dashboard.read} 在 SQL 中限制范围（spec 5.5）。shadow 或租户级持有时不加条件；否则取持有该权限的项目集 P
     * 与站点集 S，追加 {@code scope_project_id in (P) or scope_site_id in (S) or scope_site_id in (P 下的站点)}，全租户行不会命中。
     *
     * @return false 表示 P、S 都为空，调用方直接返回空页、不查库
     */
    public boolean restrictList(LambdaQueryWrapper<Dashboard> q) {
        AuthorizationContext.State auth = AuthorizationContext.current();
        if (auth == null || auth.scope().tenantPermission(READ)) {
            return true;
        }
        ScopeAccess.Grants grants = ScopeAccess.grants(auth.scope(), READ);
        if (grants.empty()) {
            return false;
        }
        q.and(w -> {
            boolean first = true;
            if (!grants.projects().isEmpty()) {
                w.in(Dashboard::getScopeProjectId, grants.projects());
                first = false;
            }
            if (!grants.sites().isEmpty()) {
                if (!first) {
                    w.or();
                }
                w.in(Dashboard::getScopeSiteId, grants.sites());
                first = false;
            }
            if (!grants.projects().isEmpty()) {
                w.or();
                // 只拼接数据库读到的数字 id 与租户 id，拼接安全
                w.inSql(Dashboard::getScopeSiteId, "select s.id from site s where s.tenant_id = " + auth.scope().tenant()
                        + " and s.project_id in (" + join(grants.projects()) + ")");
            }
        });
        return true;
    }

    /** 站点所属项目 id；站点不存在时 null。不按调用者范围过滤：结果只用于判断，不返回给调用者。 */
    private Long projectOf(long siteId) {
        Site s = AuthorizationContext.unscoped(() -> sites.selectById(siteId));
        return s == null ? null : s.getProjectId();
    }

    private static String join(Set<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
    }
}
