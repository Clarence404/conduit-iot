package dev.conduit.server.alarm.notify;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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

/**
 * 告警邮件收件人（V0.5-B spec 5.3）：在<b>发送时</b>计算，撤权、停用、关开关下一封即不再收。
 * <ul>
 *   <li>平台用户：该租户内启用、已填邮箱、「接收告警邮件」开启，且在设备所在（项目，站点）上有 {@code alarm.read} 的用户
 *       （按当前授权模式，见 {@link AuthorizationService#userAllowedAt}）。</li>
 *   <li>规则另填的邮箱。</li>
 * </ul>
 * 两者合并后按小写去重，保留首次出现的写法（用户在前、另填在后）。租户停用时没有任何收件人。
 */
@Component
public class AlarmRecipients {

    private final AppUserMapper users;
    private final TenantMapper tenants;
    private final DeviceMapper devices;
    private final SiteMapper sites;
    private final AuthorizationService authorization;

    public AlarmRecipients(AppUserMapper users, TenantMapper tenants, DeviceMapper devices, SiteMapper sites,
                           AuthorizationService authorization) {
        this.users = users;
        this.tenants = tenants;
        this.devices = devices;
        this.sites = sites;
        this.authorization = authorization;
    }

    /**
     * 计算一台设备的告警邮件收件人。在该租户上下文中读库（不在事务里），每个候选用户回源一次授权。
     *
     * @param tenantId 设备所属租户
     * @param deviceId 设备 id；设备不存在时只取另填邮箱
     * @param extra    规则另填的邮箱（可为 null）
     * @return 去重后的地址，可能为空
     */
    public List<String> emails(long tenantId, long deviceId, List<String> extra) {
        return TenantContext.callAs(tenantId, () -> {
            Tenant tenant = tenants.selectById(tenantId);
            if (tenant == null || !Tenant.ACTIVE.equals(tenant.getStatus())) {
                return List.of();
            }
            Map<String, String> byLower = new LinkedHashMap<>();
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
                        add(byLower, u.getEmail());
                    }
                }
            }
            if (extra != null) {
                extra.forEach(e -> add(byLower, e));
            }
            return new ArrayList<>(byLower.values());
        });
    }

    private static void add(Map<String, String> byLower, String email) {
        if (email == null || email.isBlank()) {
            return;
        }
        String v = email.strip();
        byLower.putIfAbsent(v.toLowerCase(Locale.ROOT), v);
    }
}
