package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * 报表计划的范围判断（V0.6-C spec 8），规则同 {@code DashboardAccess}：{@code report_schedule} 不在 SQL 范围拦截器名单内，
 * 可见性与管理权全部在这里显式判断——全租户范围要租户级绑定；项目范围要该项目或租户级绑定；站点范围要该站点、其所属项目或
 * 租户级绑定。
 * <p>写与下载另要求计划类型的数据权限（{@link ReportType#dataPermission()}）：否则能建出自己都看不到的数据的报表，
 * 再借负责人身份发到另填邮箱；只有 {@code report.read} 的自定义角色也不能借下载拿到负责人权限生成的数据。
 * <p>未设置授权上下文（shadow 模式）时范围判断一律放行，由 SecurityConfig 旧路径矩阵判定；视图的 {@code manage}
 * 在 shadow 下取「调用者是租户管理员」，与该矩阵一致。
 */
@Component
public class ReportAccess {

    /** 查看计划与运行记录。 */
    public static final String READ = "report.read";
    /** 创建、修改、删除、启停、立即运行。 */
    public static final String MANAGE = "report.manage";

    private final SiteMapper sites;

    public ReportAccess(SiteMapper sites) {
        this.sites = sites;
    }

    /**
     * 调用者是否在计划范围上持有权限：站点范围先取站点所属项目，再按（项目, 站点）判断；项目范围按（项目, null）；
     * 全租户按（null, null）。站点已不存在时不放行。shadow 模式为 true。
     */
    public boolean allows(ReportSchedule s, String permission) {
        return allows(s.getScopeProjectId(), s.getScopeSiteId(), permission);
    }

    /** 同 {@link #allows(ReportSchedule, String)}，按范围列判断（创建前的目标范围、候选人接口用）。 */
    public boolean allows(Long projectId, Long siteId, String permission) {
        if (AuthorizationContext.current() == null) {
            return true;
        }
        if (siteId != null) {
            Long project = projectOf(siteId);
            return project != null && ScopeAccess.allows(permission, project, siteId);
        }
        return ScopeAccess.allows(permission, projectId, null);
    }

    /** 可管理：范围上的 {@code report.manage} 且类型的数据权限。shadow 下为「调用者是租户管理员」。 */
    public boolean canManage(ReportSchedule s) {
        if (AuthorizationContext.current() == null) {
            return shadowAdmin();
        }
        return allows(s, MANAGE) && allows(s, s.getType().dataPermission());
    }

    /** 可下载运行文件：范围上的 {@code report.read} 且类型的数据权限。shadow 下为 true（只读用户也可下载）。 */
    public boolean canDownload(ReportSchedule s) {
        return allows(s, READ) && allows(s, s.getType().dataPermission());
    }

    /**
     * 可下载某次运行的文件（最终审查修复）：计划<b>当前</b>范围上的 {@code report.read}，且在<b>运行快照</b>的范围
     * （{@code report_run.definition.scope}）上持有快照类型的数据权限。原因：计划范围可被改窄，只按当前范围判断时，
     * 窄范围用户能下载此前宽范围生成的文件，超出他自己导出能拿到的数据。
     * <p>快照缺失或读不出范围、站点已不存在时按全租户要求（更严）；快照类型读不出时取计划当前类型。shadow 下为 true。
     *
     * @param s          计划行
     * @param definition 运行的定义快照（可为 null）
     */
    public boolean canDownloadRun(ReportSchedule s, JsonNode definition) {
        if (AuthorizationContext.current() == null) {
            return true;
        }
        if (!allows(s, READ)) {
            return false;
        }
        ReportType type = s.getType();
        Long projectId = null;
        Long siteId = null;
        if (definition != null && definition.isObject()) {
            try {
                type = ReportType.valueOf(definition.path("type").asText());
            } catch (IllegalArgumentException e) {
                // 读不出类型：沿用计划当前类型
            }
            JsonNode sc = definition.path("scope");
            String st = sc.path("type").asText("");
            Long id = sc.hasNonNull("id") && sc.get("id").canConvertToLong() ? sc.get("id").asLong() : null;
            if (ReportDefinition.SCOPE_SITE.equals(st) && id != null) {
                Long project = projectOf(id);
                if (project != null) {
                    projectId = project;
                    siteId = id;
                }
            } else if (ReportDefinition.SCOPE_PROJECT.equals(st) && id != null) {
                projectId = id;
            }
        }
        if (type == null) {
            return false;
        }
        return ScopeAccess.allows(type.dataPermission(), projectId, siteId);
    }

    /**
     * 列表按 {@code report.read} 在 SQL 中限制范围（同仪表盘）。shadow 或租户级持有时不加条件；否则取持有该权限的项目集 P 与
     * 站点集 S，追加 {@code scope_project_id in (P) or scope_site_id in (S) or scope_site_id in (P 下的站点)}，全租户行不会命中。
     *
     * @return false 表示 P、S 都为空，调用方直接返回空页、不查库
     */
    public boolean restrictList(LambdaQueryWrapper<ReportSchedule> q) {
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
                w.in(ReportSchedule::getScopeProjectId, grants.projects());
                first = false;
            }
            if (!grants.sites().isEmpty()) {
                if (!first) {
                    w.or();
                }
                w.in(ReportSchedule::getScopeSiteId, grants.sites());
                first = false;
            }
            if (!grants.projects().isEmpty()) {
                w.or();
                // 只拼接数据库读到的数字 id 与租户 id，拼接安全
                w.inSql(ReportSchedule::getScopeSiteId, "select s.id from site s where s.tenant_id = " + auth.scope().tenant()
                        + " and s.project_id in (" + join(grants.projects()) + ")");
            }
        });
        return true;
    }

    /** 站点所属项目 id；站点不存在时 null。不按调用者范围过滤：结果只用于判断。 */
    public Long projectOf(long siteId) {
        Site s = AuthorizationContext.unscoped(() -> sites.selectById(siteId));
        return s == null ? null : s.getProjectId();
    }

    /** shadow 模式下当前调用者是否为租户管理员（含代入的平台管理员，其有效角色为 TENANT_ADMIN）；没有调用者为 true。 */
    private static boolean shadowAdmin() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !(a.getPrincipal() instanceof AuthPrincipal p)) {
            return true;
        }
        return Roles.TENANT_ADMIN.equals(p.role());
    }

    private static String join(Set<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
    }
}
