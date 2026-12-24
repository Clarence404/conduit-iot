package dev.conduit.server.report;

import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.tenant.Tenant;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.web.ApiException;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * 报表运行的执行身份复核（V0.6-C spec 6.2，结构同 {@code BatchRunIdentity}）：每次生成前对计划的负责人调用一次，得到以谁的
 * 名义、在什么授权范围内取数。
 * <table>
 *   <caption>判定（自上而下取第一个）</caption>
 *   <tr><td>负责人为空、已删除或已停用</td><td>{@code OWNER_DISABLED}</td></tr>
 *   <tr><td>租户不存在或非 ACTIVE</td><td>{@code TENANT_DISABLED}（计划不停用）</td></tr>
 *   <tr><td>代入：已不是平台管理员；非代入：不属于该租户</td><td>{@code OWNER_DISABLED}</td></tr>
 *   <tr><td>shadow：非代入且已不是租户管理员</td><td>{@code OWNER_NO_ACCESS}</td></tr>
 *   <tr><td>enforce / read-only：范围上已无 {@code report.manage} 或类型的数据权限</td><td>{@code OWNER_NO_ACCESS}</td></tr>
 * </table>
 * <p><b>只读授权模式不拒绝</b>（与批量任务不同）：报表是读操作，否则全平台切到只读会把所有计划自动停用。只读模式的快照
 * {@code writable = false}，{@code ScopeAccess.allows} 对 {@code report.manage} 恒为 false，因此一律用
 * {@link ScopeAccess#holds}（不看 writable）复核。
 * <p>代入计划（{@code owner_impersonated}）：负责人是平台管理员，以「代入该租户」的身份解析，只要账号仍是平台管理员、仍启用、
 * 租户仍启用即可，不依赖代入会话。须在计划的租户上下文中调用（授权解析按当前租户读取绑定）。只读访问数据库。
 */
@Component
public class ReportRunIdentity {

    private final AppUserMapper users;
    private final TenantMapper tenants;
    private final AuthorizationService authorization;

    public ReportRunIdentity(AppUserMapper users, TenantMapper tenants, AuthorizationService authorization) {
        this.users = users;
        this.tenants = tenants;
        this.authorization = authorization;
    }

    /**
     * 检查结果。
     *
     * @param actor  执行身份（允许时非空）
     * @param scope  enforce / read-only 下负责人的授权快照（取数时设为授权上下文）；shadow 为 null（不设上下文）
     * @param denied 不允许时的原因，允许时为 null
     * @param locale 负责人保存的界面语言，没选过或不允许时为 null（按中文）
     */
    public record Result(AuthPrincipal actor, AuthorizedScope scope, RunReason denied, String locale) {

        /** 是否允许生成。 */
        public boolean allowed() {
            return denied == null;
        }

        static Result deny(RunReason reason) {
            return new Result(null, null, reason, null);
        }
    }

    /**
     * 复核计划负责人。
     *
     * @param s         计划行（需 tenantId、ownerUserId、ownerImpersonated）
     * @param type      报表类型（决定数据权限）
     * @param projectId 解析出的范围项目；全租户为 null
     * @param siteId    解析出的范围站点；可为 null
     */
    public Result check(ReportSchedule s, ReportType type, Long projectId, Long siteId) {
        long tenantId = s.getTenantId();
        AppUser user = s.getOwnerUserId() == null ? null : users.selectById(s.getOwnerUserId());
        if (user == null || !AppUser.ACTIVE.equals(user.getStatus())) {
            return Result.deny(RunReason.OWNER_DISABLED);
        }
        Tenant tenant = tenants.selectById(tenantId);
        if (tenant == null || !Tenant.ACTIVE.equals(tenant.getStatus())) {
            return Result.deny(RunReason.TENANT_DISABLED);
        }
        boolean impersonated = Boolean.TRUE.equals(s.getOwnerImpersonated());
        AuthPrincipal actor;
        if (impersonated) {
            if (!Roles.PLATFORM_ADMIN.equals(user.getRole())) {
                return Result.deny(RunReason.OWNER_DISABLED);
            }
            actor = new AuthPrincipal(user.getId(), tenantId, user.getUsername(), Roles.TENANT_ADMIN, user.getId(), false);
        } else {
            if (!Objects.equals(user.getTenantId(), tenantId)) {
                return Result.deny(RunReason.OWNER_DISABLED);
            }
            actor = new AuthPrincipal(user.getId(), tenantId, user.getUsername(), user.getRole());
        }
        if (!authorization.enforcing()) {
            // shadow：旧角色矩阵，管理报表要租户管理员（或代入的平台管理员）
            if (!impersonated && !Roles.TENANT_ADMIN.equals(user.getRole())) {
                return Result.deny(RunReason.OWNER_NO_ACCESS);
            }
            return new Result(actor, null, null, user.getLocale());
        }
        AuthorizedScope scope;
        try {
            scope = authorization.resolve(actor);
        } catch (ApiException e) {
            // 账号、租户、代入身份已在上面逐项检查，这里只剩并发变化
            return Result.deny(RunReason.OWNER_DISABLED);
        }
        if (!ScopeAccess.holds(scope, ReportAccess.MANAGE, projectId, siteId)
                || !ScopeAccess.holds(scope, type.dataPermission(), projectId, siteId)) {
            return Result.deny(RunReason.OWNER_NO_ACCESS);
        }
        return new Result(actor, scope, null, user.getLocale());
    }
}
