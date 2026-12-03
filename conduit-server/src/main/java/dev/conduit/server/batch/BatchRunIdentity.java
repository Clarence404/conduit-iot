package dev.conduit.server.batch;

import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.tenant.Tenant;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.web.ApiException;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * 批量任务的执行身份检查（V0.4-A3 spec 7）：执行器每轮对 RUNNING 任务调用一次，得到以谁的名义、在什么授权范围内调用 A1 / A2。
 * <p>执行身份 = {@code run_as_user_id}（创建人，或最后一次「继续」的人）。任一情形判为无权，任务转 PAUSED(PERMISSION)：
 * <ul>
 *   <li>账号已删除或已停用；租户已删除或已停用；</li>
 *   <li>授权模式为 {@code read-only}（整个平台只读时整个任务暂停，不逐台跳过）；</li>
 *   <li>{@code enforce}：解析出的授权范围在任务范围（{@code scope_project_id} / {@code scope_site_id}）上已无 {@code batch.manage}；</li>
 *   <li>{@code shadow}：按旧角色矩阵，执行身份不再是租户管理员。</li>
 * </ul>
 * <p><b>代入租户</b>（{@code impersonated = true}）：执行身份是平台管理员，以「代入该租户」的身份解析——
 * {@link AuthorizationService#resolve} 对代入身份要求账号仍是平台管理员，并给出租户级 TENANT_OWNER 权限；
 * 不依赖代入会话是否仍存在，只要该账号仍启用、租户仍启用。
 * <p>必须在任务的租户上下文中调用（{@code TenantContext.callAs}），因为授权解析按当前租户读取绑定。
 */
@Component
public class BatchRunIdentity {

    private final AppUserMapper users;
    private final TenantMapper tenants;
    private final AuthorizationService authorization;

    public BatchRunIdentity(AppUserMapper users, TenantMapper tenants, AuthorizationService authorization) {
        this.users = users;
        this.tenants = tenants;
        this.authorization = authorization;
    }

    /**
     * 检查结果。
     *
     * @param actor  执行身份（允许时非空）；代入任务为「代入该租户的平台管理员」
     * @param scope  enforce / read-only 下解析出的授权范围；shadow 模式为 null（与单设备接口一致，不设请求范围、不逐台检查）
     * @param denied 无权时的说明（仅用于日志），允许时为 null
     */
    public record Result(AuthPrincipal actor, AuthorizedScope scope, String denied) {

        /** 是否允许继续执行。 */
        public boolean allowed() {
            return denied == null;
        }

        static Result deny(String why) {
            return new Result(null, null, why);
        }
    }

    /**
     * 检查任务的执行身份。只读访问数据库，不改任何数据。
     *
     * @param job 任务（需 tenantId、runAsUserId、impersonated、scopeProjectId、scopeSiteId）
     */
    public Result check(BatchJob job) {
        long tenantId = job.getTenantId();
        AppUser user = job.getRunAsUserId() == null ? null : users.selectById(job.getRunAsUserId());
        if (user == null || !AppUser.ACTIVE.equals(user.getStatus())) {
            return Result.deny("run-as user missing or disabled");
        }
        Tenant tenant = tenants.selectById(tenantId);
        if (tenant == null || !Tenant.ACTIVE.equals(tenant.getStatus())) {
            return Result.deny("tenant missing or disabled");
        }
        if ("read-only".equals(authorization.mode())) {
            return Result.deny("authorization mode is read-only");
        }
        boolean impersonated = Boolean.TRUE.equals(job.getImpersonated());
        AuthPrincipal actor;
        if (impersonated) {
            if (!Roles.PLATFORM_ADMIN.equals(user.getRole())) {
                return Result.deny("impersonating user is no longer a platform admin");
            }
            actor = new AuthPrincipal(user.getId(), tenantId, user.getUsername(), Roles.TENANT_ADMIN, user.getId(), false);
        } else {
            if (!Objects.equals(user.getTenantId(), tenantId)) {
                return Result.deny("run-as user does not belong to the tenant");
            }
            actor = new AuthPrincipal(user.getId(), tenantId, user.getUsername(), user.getRole());
        }
        if (!authorization.enforcing()) {
            // shadow：旧角色矩阵，只有租户管理员（或代入的平台管理员）可执行写操作
            if (!impersonated && !Roles.TENANT_ADMIN.equals(user.getRole())) {
                return Result.deny("run-as user is no longer a tenant admin");
            }
            return new Result(actor, null, null);
        }
        AuthorizedScope scope;
        try {
            scope = authorization.resolve(actor);
        } catch (ApiException e) {
            return Result.deny("authorization resolve failed: " + e.getMessage());
        }
        if (!BatchAccess.allows(scope, BatchAccess.MANAGE, job.getScopeProjectId(), job.getScopeSiteId())) {
            return Result.deny("run-as user no longer holds batch.manage on the job scope");
        }
        return new Result(actor, scope, null);
    }
}
