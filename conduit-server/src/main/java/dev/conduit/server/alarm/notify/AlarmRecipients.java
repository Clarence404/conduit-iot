package dev.conduit.server.alarm.notify;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.alarm.AlarmAssigneeService;
import dev.conduit.server.alarm.AlarmService;
import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.tenant.Tenant;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 告警邮件收件人（V0.5-B spec 5.3）：在<b>发送时</b>计算，撤权、停用、关开关下一封即不再收。
 * <ul>
 *   <li>平台用户：该租户内启用、已填邮箱、「接收告警邮件」开启，且在设备所在（项目，站点）上有 {@code alarm.read} 的用户
 *       （按当前授权模式，见 {@link AuthorizationService#userAllowedAt}）。</li>
 *   <li>规则另填的邮箱。</li>
 * </ul>
 * 两者合并后按小写去重，保留首次出现的写法（用户在前、另填在后）。租户停用时没有任何收件人。
 *
 * <p>指派邮件（V0.6-B spec 3.2）只有一个固定收件人，见 {@link #assignee}。
 */
@Component
public class AlarmRecipients {

    private final AppUserMapper users;
    private final TenantMapper tenants;
    private final DeviceMapper devices;
    private final SiteMapper sites;
    private final AuthorizationService authorization;
    private final AlarmAssigneeService assignees;

    /** 指派邮件的收件人：邮箱与邮件里显示的名字（显示名，未填时为用户名）。 */
    public record Assignee(String email, String name, String locale) {
    }

    /**
     * 一个收件地址。
     *
     * @param locale 邮件语言：用户为自己的界面语言，规则另填的邮箱为规则创建人的界面语言；null 为中文
     */
    public record Recipient(String email, String locale) {
    }

    public AlarmRecipients(AppUserMapper users, TenantMapper tenants, DeviceMapper devices, SiteMapper sites,
                           AuthorizationService authorization, AlarmAssigneeService assignees) {
        this.users = users;
        this.tenants = tenants;
        this.devices = devices;
        this.sites = sites;
        this.authorization = authorization;
        this.assignees = assignees;
    }

    /**
     * 指派邮件发送时复核被指派人（V0.6-B spec 3.2）：租户启用、账号启用且属于该租户、邮箱非空、「接收告警邮件」开启、
     * 仍对该设备有 {@code alarm.read}（{@link AlarmAssigneeService#canReceive}，与指派时同一判断）。在该租户上下文中读库。
     *
     * @param tenantId 告警所属租户
     * @param deviceId 告警设备
     * @param userId   被指派人（发件箱行的 {@code recipient_user_id}）；null 视为不满足
     * @return 满足时为收件人，任一不满足时为空（调用方记 SENT + {@code NO_RECIPIENTS}）
     */
    public Optional<Assignee> assignee(long tenantId, long deviceId, Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        return TenantContext.callAs(tenantId, () -> {
            Tenant tenant = tenants.selectById(tenantId);
            if (tenant == null || !Tenant.ACTIVE.equals(tenant.getStatus())) {
                return Optional.empty();
            }
            // app_user 不受租户拦截器过滤：显式核对租户
            AppUser u = users.selectById(userId);
            if (u == null || !Objects.equals(u.getTenantId(), tenantId) || !AppUser.ACTIVE.equals(u.getStatus())
                    || u.getEmail() == null || u.getEmail().isBlank() || !Boolean.TRUE.equals(u.getAlarmEmailEnabled())) {
                return Optional.empty();
            }
            Device device = devices.selectById(deviceId);
            if (!assignees.canReceive(u.getId(), device)) {
                return Optional.empty();
            }
            String name = u.getDisplayName() == null || u.getDisplayName().isBlank() ? u.getUsername()
                    : u.getDisplayName();
            return Optional.of(new Assignee(u.getEmail().strip(), name, u.getLocale()));
        });
    }

    /**
     * 计算一台设备的告警邮件收件人。在该租户上下文中读库（不在事务里），每个候选用户回源一次授权。
     *
     * @param tenantId 设备所属租户
     * @param deviceId 设备 id；设备不存在时只取另填邮箱
     * @param extra    规则另填的邮箱（可为 null）
     * @param extraLocale 另填邮箱的语言（规则创建人的界面语言），null 为中文
     * @return 去重后的地址与各自的语言（同一地址既是用户又被另填时按用户），可能为空
     */
    public List<Recipient> emails(long tenantId, long deviceId, List<String> extra, String extraLocale) {
        return TenantContext.callAs(tenantId, () -> {
            Tenant tenant = tenants.selectById(tenantId);
            if (tenant == null || !Tenant.ACTIVE.equals(tenant.getStatus())) {
                return List.of();
            }
            Map<String, Recipient> byLower = new LinkedHashMap<>();
            Device device = devices.selectById(deviceId);
            Site site = device == null || device.getSiteId() == null ? null : sites.selectById(device.getSiteId());
            if (site != null) {
                // app_user 不受租户拦截器过滤，必须显式带 tenant_id
                List<AppUser> candidates = users.selectList(new LambdaQueryWrapper<AppUser>()
                        .eq(AppUser::getTenantId, tenantId)
                        .eq(AppUser::getStatus, AppUser.ACTIVE)
                        .eq(AppUser::getAlarmEmailEnabled, true)
                        .isNotNull(AppUser::getEmail)
                        .orderByAsc(AppUser::getId));
                for (AppUser u : candidates) {
                    if (u.getEmail().isBlank()) {
                        continue;
                    }
                    if (authorization.userAllowedAt(u.getId(), AlarmService.READ, site.getProjectId(), site.getId())) {
                        add(byLower, u.getEmail(), u.getLocale());
                    }
                }
            }
            if (extra != null) {
                extra.forEach(e -> add(byLower, e, extraLocale));
            }
            return new ArrayList<>(byLower.values());
        });
    }

    private static void add(Map<String, Recipient> byLower, String email, String locale) {
        if (email == null || email.isBlank()) {
            return;
        }
        String v = email.strip();
        byLower.putIfAbsent(v.toLowerCase(Locale.ROOT), new Recipient(v, locale));
    }
}
