package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.alarm.AlarmDtos.UserRef;
import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.batch.BatchAccess;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 告警指派的候选人与被指派人校验（V0.6-B spec 3.2、3.7）。
 * <ul>
 *   <li>{@link #canReceive}：被指派人能否看到（并接收）某台设备的告警 —— 同租户、账号与租户启用、在设备所在（项目，站点）上有
 *       {@code alarm.read}，与告警收件人计算同一方法（{@link AuthorizationService#userAllowedAt}，shadow 下本租户启用用户都可）。
 *       指派校验与 Task 3 指派邮件发送时的复核共用。</li>
 *   <li>{@link #forAlarm}：单条告警的候选人（调用者须对告警设备有 {@code alarm.ack}，否则 404）。</li>
 *   <li>{@link #forTenant}：告警中心「指派给」筛选用的租户级候选人，只列与调用者共享 {@code alarm.read} 位置的用户，
 *       不泄露全租户用户名单（spec 第 11 节决定 8）。</li>
 * </ul>
 * {@code app_user} 不受租户拦截器过滤，查询一律显式带当前租户。候选人先在 SQL 中按 keyword（用户名或显示名包含，通配符按字面量）
 * 取最多 {@value #SCAN_LIMIT} 个启用用户、按用户名排序，逐个判断授权后截取前 {@value #RESULT_LIMIT} 个。
 */
@Service
public class AlarmAssigneeService {

    /** SQL 中最多扫描的候选用户数。 */
    static final int SCAN_LIMIT = 1000;
    /** 返回的候选人上限。 */
    static final int RESULT_LIMIT = 50;

    private final AlarmMapper alarms;
    private final DeviceMapper devices;
    private final SiteMapper sites;
    private final AppUserMapper users;
    private final AuthorizationService authorization;

    public AlarmAssigneeService(AlarmMapper alarms, DeviceMapper devices, SiteMapper sites, AppUserMapper users,
                                AuthorizationService authorization) {
        this.alarms = alarms;
        this.devices = devices;
        this.sites = sites;
        this.users = users;
        this.authorization = authorization;
    }

    /**
     * 用户能否被指派（并接收邮件）该设备的告警：在设备所在（项目，站点）上持有 {@code alarm.read}。
     * 须在设备所属租户的上下文中调用；账号停用、他租户、租户停用、设备没有站点时为 false。每次回源数据库。
     */
    public boolean canReceive(long userId, Device device) {
        if (device == null || device.getSiteId() == null) {
            return false;
        }
        // 站点按 id 读取、不按调用者范围过滤：判断的是被指派人而不是调用者的权限（后台调用时也没有请求范围）
        Site site = AuthorizationContext.unscoped(() -> sites.selectById(device.getSiteId()));
        return site != null && authorization.userAllowedAt(userId, AlarmService.READ, site.getProjectId(), site.getId());
    }

    /**
     * 单条告警的候选人：对告警设备有 {@code alarm.read} 的本租户启用用户（最多 50 个，按用户名排序）。
     *
     * @throws ApiException 404（告警不存在、其他租户或设备不在调用者 alarm.ack 范围）
     */
    public List<UserRef> forAlarm(AuthPrincipal actor, long alarmId, String keyword) {
        AlarmEntity a = alarms.selectById(alarmId);
        Device device = a == null ? null
                : BatchAccess.withPermission(AlarmService.ACK, () -> devices.selectById(a.getDeviceId()));
        if (device == null) {
            throw ApiException.notFound("告警不存在");
        }
        return filter(keyword, u -> canReceive(u.getId(), device));
    }

    /**
     * 租户级候选人（告警中心「指派给」筛选）。shadow 授权模式下为本租户全部启用用户；enforce / read-only 下保留在调用者持有
     * {@code alarm.read} 的任一位置上也持有 {@code alarm.read} 的用户：调用者租户级持有时为任意位置持有的用户；否则为租户级持有，
     * 或在调用者 {@code alarm.read} 授权的某个项目（项目级 / 租户级绑定）或某个站点（该站点、其项目或租户级绑定）上持有的用户。
     */
    public List<UserRef> forTenant(AuthPrincipal actor, String keyword) {
        if (!authorization.enforcing()) {
            return filter(keyword, u -> true);
        }
        AuthorizationContext.State state = AuthorizationContext.current();
        if (state == null) {
            // enforce 下请求必经权限网关设置范围；没有范围时失败关闭
            return List.of();
        }
        AuthorizedScope caller = state.scope();
        if (caller.tenantPermission(AlarmService.READ)) {
            return filter(keyword, u -> {
                AuthorizedScope s = authorization.userScope(u.getId());
                return s != null && s.any(AlarmService.READ);
            });
        }
        ScopeAccess.Grants grants = ScopeAccess.grants(caller, AlarmService.READ);
        // 调用者的站点授权要连同所属项目判断（项目级绑定的用户在该站点上同样持有）
        Map<Long, Long> projectBySite = grants.sites().isEmpty() ? Map.of()
                : AuthorizationContext.unscoped(() -> sites.selectBatchIds(grants.sites())).stream()
                .collect(Collectors.toMap(Site::getId, Site::getProjectId));
        return filter(keyword, u -> {
            AuthorizedScope s = authorization.userScope(u.getId());
            if (s == null) {
                return false;
            }
            if (s.tenantPermission(AlarmService.READ)) {
                return true;
            }
            for (long project : grants.projects()) {
                if (s.permissionsAt(project, null).contains(AlarmService.READ)) {
                    return true;
                }
            }
            for (Map.Entry<Long, Long> e : projectBySite.entrySet()) {
                if (s.permissionsAt(e.getValue(), e.getKey()).contains(AlarmService.READ)) {
                    return true;
                }
            }
            return false;
        });
    }

    /** SQL 取最多 1,000 个匹配 keyword 的本租户启用用户（按用户名），逐个判断后截取前 50 个。 */
    private List<UserRef> filter(String keyword, Predicate<AppUser> keep) {
        String k = keyword == null || keyword.isBlank() ? null : likeLiteral(keyword.strip());
        // app_user 不受租户拦截器过滤：显式按当前租户查
        List<AppUser> candidates = users.selectList(new LambdaQueryWrapper<AppUser>()
                .eq(AppUser::getTenantId, TenantContext.require())
                .eq(AppUser::getStatus, AppUser.ACTIVE)
                .and(k != null, w -> w.like(AppUser::getUsername, k).or().like(AppUser::getDisplayName, k))
                .orderByAsc(AppUser::getUsername)
                .last("limit " + SCAN_LIMIT));
        List<UserRef> out = new ArrayList<>();
        for (AppUser u : candidates) {
            if (keep.test(u)) {
                out.add(new UserRef(u.getUsername(), u.getDisplayName()));
                if (out.size() >= RESULT_LIMIT) {
                    break;
                }
            }
        }
        return out;
    }

    /** 把 LIKE 通配符按字面量转义（PostgreSQL LIKE 缺省转义符为反斜杠）。 */
    static String likeLiteral(String keyword) {
        return keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
