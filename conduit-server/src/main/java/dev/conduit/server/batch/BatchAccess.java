package dev.conduit.server.batch;

import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.authorization.ScopeAccess;

import java.util.Set;
import java.util.function.Supplier;

/**
 * 批量任务的范围判断（V0.4-A3 spec 6.5）。batch_job 没有现成的范围拦截，可见性与控制权按任务范围显式判断：
 * <ul>
 *   <li>范围是项目或站点：在该项目（或该站点）上持有权限即可（租户级绑定覆盖一切）；</li>
 *   <li>范围是全租户（项目、站点均为空）：须在租户级持有。</li>
 * </ul>
 * 未设置授权上下文（shadow 授权模式）时一律放行，旧路径矩阵（租户管理员可管、只读可看）已由 SecurityConfig 判定。
 * <p>V0.6-A 起通用逻辑移到 {@link ScopeAccess}，本类只保留批量权限码并委托，批量与告警的调用方不变。
 */
public final class BatchAccess {

    /** 查看任务。 */
    public static final String READ = "batch.read";
    /** 预览、创建、暂停、继续、取消。 */
    public static final String MANAGE = "batch.manage";

    private BatchAccess() {
    }

    /**
     * 授权范围是否在给定任务范围上持有权限，见 {@link ScopeAccess#allows(AuthorizedScope, String, Long, Long)}。
     *
     * @param scope      调用者的授权快照；null 表示 shadow 模式，直接放行
     * @param permission 权限码；非 {@code .read} 权限在只读模式下不成立
     * @param projectId  任务范围项目；null 表示全租户
     * @param siteId     任务范围站点；可为 null
     */
    public static boolean allows(AuthorizedScope scope, String permission, Long projectId, Long siteId) {
        return ScopeAccess.allows(scope, permission, projectId, siteId);
    }

    /** 当前请求的授权上下文是否在给定任务范围上持有权限（shadow 模式为 true）。 */
    public static boolean allows(String permission, Long projectId, Long siteId) {
        return ScopeAccess.allows(permission, projectId, siteId);
    }

    /**
     * 持有某权限的项目与站点（只看项目 / 站点级绑定），见 {@link ScopeAccess#grants}。供列表按范围过滤：任务的
     * scope_project_id 在前者中，或 scope_site_id 在后者中即可见；租户级持有时调用方不应再过滤。
     */
    public static Grants grants(AuthorizedScope scope, String permission) {
        ScopeAccess.Grants g = ScopeAccess.grants(scope, permission);
        return new Grants(g.projects(), g.sites());
    }

    /** 持有某权限的项目 id 与站点 id。 */
    public record Grants(Set<Long> projects, Set<Long> sites) {
        public boolean empty() {
            return projects.isEmpty() && sites.isEmpty();
        }
    }

    /**
     * 以另一个权限码临时替换当前线程的授权上下文执行，见 {@link ScopeAccess#withPermission}。
     * <p>用途：批量接口的请求以 batch.* 进入，圈选设备要按任务类型的目标权限点（{@code device.command} 或 {@code device.secret.rotate}）、列设备明细要按 {@code device.read} 过滤。
     */
    public static <T> T withPermission(String permission, Supplier<T> action) {
        return ScopeAccess.withPermission(permission, action);
    }
}
