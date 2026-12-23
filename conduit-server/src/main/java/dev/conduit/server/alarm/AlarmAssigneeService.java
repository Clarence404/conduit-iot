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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 告警指派的候选人与被指派人校验（V0.6-B spec 3.2、3.7）。
 * <ul>
 *   <li>{@link #canReceive}：被指派人能否看到（并接收）某台设备的告警 —— 同租户、账号与租户启用、在设备所在（项目，站点）上有
 *       {@code alarm.read}，与告警收件人计算同一方法（{@link AuthorizationService#userAllowedAt}，shadow 下本租户启用用户都可）。
 *       Task 3 指派邮件发送时的复核复用它；指派请求内批量判断用 {@link #receivableSites}（同一语义，按站点去重）。</li>
 *   <li>{@link #forAlarm}：单条告警的候选人（调用者须对告警设备有 {@code alarm.ack}，否则 404）。</li>
 *   <li>{@link #forTenant}：告警中心「指派给」筛选用的租户级候选人，只列与调用者的 {@code alarm.read} 授权范围有重叠的用户，
 *       不泄露全租户用户名单（spec 第 11 节决定 8）。</li>
 * </ul>
 * {@code app_user} 不受租户拦截器过滤，查询一律显式带当前租户。候选人先在 SQL 中按 keyword（用户名或显示名包含，通配符按字面量）
 * 取最多 {@value #SCAN_LIMIT} 个启用用户、按用户名排序，每 {@value #CHUNK} 个一批解析授权（租户状态与兼容所有者每请求只查一次，
 * 站点所属项目按批一次查询），凑满 {@value #RESULT_LIMIT} 个即停。
 */
@Service
public class AlarmAssigneeService {

    private static final Logger log = LoggerFactory.getLogger(AlarmAssigneeService.class);

    /** SQL 中最多扫描的候选用户数。 */
    static final int SCAN_LIMIT = 1000;
    /** 返回的候选人上限。 */
    static final int RESULT_LIMIT = 50;
    /** 逐批解析授权的用户数（每批一次站点查询）。 */
    static final int CHUNK = 100;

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
     * 批量版 {@link #canReceive}（指派请求在事务前调用）：对一组设备的不同站点各判断一次，站点一次查询、被指派人的授权只解析一次。
     *
     * @return 站点 id → 被指派人能否接收该站点设备的告警；没有站点的设备不在结果中（视为不能）
     */
    public Map<Long, Boolean> receivableSites(AppUser user, Collection<Device> devs) {
        List<Long> siteIds = devs.stream().map(Device::getSiteId).filter(Objects::nonNull).distinct().toList();
        if (siteIds.isEmpty()) {
            return Map.of();
        }
        AuthorizationService.UserScopes scopes = authorization.userScopes();
        Map<Long, Boolean> out = new HashMap<>();
        for (Site s : AuthorizationContext.unscoped(() -> sites.selectBatchIds(siteIds))) {
            out.put(s.getId(), scopes.allowedAt(user, AlarmService.READ, s.getProjectId(), s.getId()));
        }
        return out;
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
            throw ApiException.legacyNotFound("告警不存在");
        }
        Site site = device.getSiteId() == null ? null
                : AuthorizationContext.unscoped(() -> sites.selectById(device.getSiteId()));
        if (site == null) {
            return List.of();
        }
        AuthorizationService.UserScopes scopes = authorization.userScopes();
        return filter(keyword, chunk -> { },
                u -> scopes.allowedAt(u, AlarmService.READ, site.getProjectId(), site.getId()));
    }

    /**
     * 租户级候选人（告警中心「指派给」筛选）。shadow 授权模式下为本租户全部启用用户；enforce / read-only 下保留与调用者的
     * {@code alarm.read} 授权范围有重叠的用户：
     * <ul>
     *   <li>调用者租户级持有：在任意位置持有 {@code alarm.read} 的用户；</li>
     *   <li>否则：用户租户级持有；或对调用者的某个项目 P，用户在 P 上（项目级绑定）或 P 内某个站点上（站点级绑定）持有；
     *       或对调用者的某个站点 S，用户在 S 上（含 S 所属项目的项目级绑定）持有。</li>
     * </ul>
     * enforce 下没有请求授权上下文时失败关闭（返回空）。
     */
    public List<UserRef> forTenant(AuthPrincipal actor, String keyword) {
        if (!authorization.enforcing()) {
            return filter(keyword, chunk -> { }, u -> true);
        }
        AuthorizationContext.State state = AuthorizationContext.current();
        if (state == null) {
            log.debug("Alarm assignee candidates without authorization context, returning none: user={}",
                    actor.username());
            return List.of();
        }
        AuthorizedScope caller = state.scope();
        AuthorizationService.UserScopes scopes = authorization.userScopes();
        if (caller.tenantPermission(AlarmService.READ)) {
            return filter(keyword, chunk -> { }, u -> {
                AuthorizedScope s = scopes.scope(u);
                return s != null && s.any(AlarmService.READ);
            });
        }
        ScopeAccess.Grants grants = ScopeAccess.grants(caller, AlarmService.READ);
        // 站点 → 所属项目：调用者的站点授权与候选用户的站点授权共用，按批一次查询（不按调用者范围过滤）
        Map<Long, Long> projectBySite = new HashMap<>();
        loadProjects(grants.sites(), projectBySite);
        Consumer<List<AppUser>> prepare = chunk -> {
            Set<Long> missing = new HashSet<>();
            for (AppUser u : chunk) {
                AuthorizedScope s = scopes.scope(u);
                if (s != null) {
                    siteGrants(s).stream().filter(id -> !projectBySite.containsKey(id)).forEach(missing::add);
                }
            }
            loadProjects(missing, projectBySite);
        };
        return filter(keyword, prepare, u -> {
            AuthorizedScope s = scopes.scope(u);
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
            // 用户只绑定了调用者某个项目内的站点
            for (long site : siteGrants(s)) {
                // 站点可能已删除（没有所属项目）：不可变集合的 contains(null) 会抛 NullPointerException
                Long project = projectBySite.get(site);
                if (project != null && grants.projects().contains(project)) {
                    return true;
                }
            }
            for (long site : grants.sites()) {
                Long project = projectBySite.get(site);
                if (project != null && s.permissionsAt(project, site).contains(AlarmService.READ)) {
                    return true;
                }
            }
            return false;
        });
    }

    /** 用户持有 alarm.read 的站点级绑定的站点 id。 */
    private static Set<Long> siteGrants(AuthorizedScope s) {
        return s.grants().stream()
                .filter(g -> "SITE".equals(g.scope()) && g.site() != null && g.permissions().contains(AlarmService.READ))
                .map(AuthorizedScope.Grant::site).collect(Collectors.toSet());
    }

    /** 一次查询补齐站点所属项目（不按调用者范围过滤，与其他 unscoped 读取相同）。 */
    private void loadProjects(Collection<Long> siteIds, Map<Long, Long> into) {
        if (siteIds.isEmpty()) {
            return;
        }
        List<Long> ids = List.copyOf(siteIds);
        AuthorizationContext.unscoped(() -> sites.selectBatchIds(ids))
                .forEach(s -> into.put(s.getId(), s.getProjectId()));
    }

    /**
     * SQL 取最多 1,000 个匹配 keyword 的本租户启用用户（按用户名），每 {@value #CHUNK} 个先调用 {@code prepare}（批量预取），
     * 再逐个判断，凑满 50 个即停。
     */
    private List<UserRef> filter(String keyword, Consumer<List<AppUser>> prepare, Predicate<AppUser> keep) {
        String k = keyword == null || keyword.isBlank() ? null : likeLiteral(keyword.strip());
        // app_user 不受租户拦截器过滤：显式按当前租户查
        List<AppUser> candidates = users.selectList(new LambdaQueryWrapper<AppUser>()
                .eq(AppUser::getTenantId, TenantContext.require())
                .eq(AppUser::getStatus, AppUser.ACTIVE)
                .and(k != null, w -> w.like(AppUser::getUsername, k).or().like(AppUser::getDisplayName, k))
                .orderByAsc(AppUser::getUsername)
                .last("limit " + SCAN_LIMIT));
        List<UserRef> out = new ArrayList<>();
        for (int from = 0; from < candidates.size() && out.size() < RESULT_LIMIT; from += CHUNK) {
            List<AppUser> chunk = candidates.subList(from, Math.min(from + CHUNK, candidates.size()));
            prepare.accept(chunk);
            for (AppUser u : chunk) {
                if (keep.test(u)) {
                    out.add(new UserRef(u.getUsername(), u.getDisplayName()));
                    if (out.size() >= RESULT_LIMIT) {
                        break;
                    }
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
