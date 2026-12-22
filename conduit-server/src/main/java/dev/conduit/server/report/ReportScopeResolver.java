package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.organization.OrganizationScope;
import dev.conduit.server.organization.Project;
import dev.conduit.server.organization.ProjectMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 生成时按快照中的编码重新解析报表范围（V0.6-C spec 5.1）。须在计划租户的上下文中调用。
 * <ul>
 *   <li>项目 / 站点按<b>编码</b>查询，查不到（已删除、改了编码）或查出的 id 与快照不同 → {@link ScopeGoneException}
 *   （运行 FAILED(SCOPE_NOT_FOUND)，计划自动停用）。</li>
 *   <li>按编码查对象不经授权范围过滤（{@link AuthorizationContext#unscoped}）：负责人是否还在该范围上持有权限由
 *   {@link ReportRunIdentity} 用解析出的 id 复核，失权记 {@code OWNER_NO_ACCESS}，与「对象没了」区分开（实施时裁定）。</li>
 *   <li>生成线程在执行身份复核<b>之前</b>调用本方法，此时还没有设授权上下文，因此项目范围的站点列表是该项目下的全部站点
 *   （{@code ScopeAccess.withPermission} 在没有上下文时直接执行，不过滤）。这不会放宽数据范围：之后生成时设好
 *   {@code AuthorizationContext(负责人快照, 数据权限)}，设备与告警由 SQL 范围拦截器按负责人的数据权限再过滤。</li>
 * </ul>
 */
@Component
public class ReportScopeResolver {

    private final ProjectMapper projects;
    private final SiteMapper sites;

    public ReportScopeResolver(ProjectMapper projects, SiteMapper sites) {
        this.projects = projects;
        this.sites = sites;
    }

    /**
     * 解析结果。
     *
     * @param projectId 范围项目（站点范围为站点所属项目）；全租户为 null
     * @param siteId    范围站点；全租户与项目范围为 null
     * @param scope     设备 / 告警的组织筛选；全租户为 null（不按组织筛选）
     */
    public record Resolved(Long projectId, Long siteId, OrganizationScope scope) {
        /** 全租户。 */
        public static final Resolved TENANT = new Resolved(null, null, null);
    }

    /** 范围对象已不存在、改了编码或与快照不符。 */
    public static final class ScopeGoneException extends RuntimeException {
        public ScopeGoneException(String message) {
            super(message);
        }
    }

    /**
     * 解析快照中的范围。
     *
     * @param snap           入队时的范围快照
     * @param dataPermission 类型的数据权限（项目范围的站点列表按它查询）
     * @throws ScopeGoneException 查不到或 id 不符；范围类型不认识
     */
    public Resolved resolve(ScopeSnapshot snap, String dataPermission) {
        String type = snap.type();
        if (ReportDefinition.SCOPE_TENANT.equals(type)) {
            return Resolved.TENANT;
        }
        if (snap.code() == null || snap.id() == null) {
            throw new ScopeGoneException("scope snapshot lacks code or id");
        }
        if (ReportDefinition.SCOPE_PROJECT.equals(type)) {
            Project p = AuthorizationContext.unscoped(() -> projects.selectOne(
                    new LambdaQueryWrapper<Project>().eq(Project::getCode, snap.code())));
            if (p == null || !snap.id().equals(p.getId())) {
                throw new ScopeGoneException("project not found or changed");
            }
            List<Long> siteIds = ScopeAccess.withPermission(dataPermission, () -> sites.selectList(
                    new LambdaQueryWrapper<Site>().select(Site::getId).eq(Site::getProjectId, p.getId())))
                    .stream().map(Site::getId).toList();
            return new Resolved(p.getId(), null,
                    new OrganizationScope(OrganizationScope.Kind.PROJECT, p.getId(), null, null, siteIds, null));
        }
        if (ReportDefinition.SCOPE_SITE.equals(type)) {
            Site s = AuthorizationContext.unscoped(() -> sites.selectOne(
                    new LambdaQueryWrapper<Site>().eq(Site::getCode, snap.code())));
            if (s == null || !snap.id().equals(s.getId())) {
                throw new ScopeGoneException("site not found or changed");
            }
            return new Resolved(s.getProjectId(), s.getId(), new OrganizationScope(OrganizationScope.Kind.SITE,
                    s.getProjectId(), s.getId(), null, List.of(s.getId()), null));
        }
        throw new ScopeGoneException("unknown scope type");
    }
}
