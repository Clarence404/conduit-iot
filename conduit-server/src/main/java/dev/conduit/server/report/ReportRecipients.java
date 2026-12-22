package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.report.ReportScheduleRecipientMapper.RecipientRow;
import dev.conduit.server.tenant.TenantContext;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 报表邮件收件人（V0.6-C spec 7.2），在<b>发送时</b>计算，撤权、停用、移除收件人下一轮即生效：
 * <ul>
 *   <li>计划点名的用户：账号启用且属于该租户、租户启用、邮箱非空，且在计划范围上持有该类型的数据权限
 *   （{@link AuthorizationService.UserScopes#allowedAtScope}，全租户范围要求租户级持有；shadow 下租户内启用用户一律可读）。</li>
 *   <li>计划另填的邮箱（不经权限判断）。</li>
 * </ul>
 * <b>不看 {@code alarm_email_enabled}</b>：那是告警通知的开关，报表收件人是管理者逐个点名的。两者合并后按小写去重，
 * 保留首次出现的写法（用户按用户名在前、另填在后）。租户停用时没有任何收件人。
 */
@Component
public class ReportRecipients {

    private final ReportScheduleRecipientMapper recipients;
    private final AppUserMapper users;

    public ReportRecipients(ReportScheduleRecipientMapper recipients, AppUserMapper users) {
        this.recipients = recipients;
        this.users = users;
    }

    /**
     * 计算一份报表的收件人。须在计划租户的上下文中调用。
     *
     * @param s         计划行（取 id 与另填邮箱）
     * @param type      报表类型（决定数据权限）
     * @param projectId 范围项目 id；全租户为 null
     * @param siteId    范围站点 id；全租户与项目范围为 null
     * @param scopes    本轮的授权解析器（同一轮内复用，不跨轮缓存）
     * @return 去重后的地址，可能为空
     */
    public List<String> emails(ReportSchedule s, ReportType type, Long projectId, Long siteId,
                               AuthorizationService.UserScopes scopes) {
        if (!scopes.tenantActive()) {
            return List.of();
        }
        Map<String, String> byLower = new LinkedHashMap<>();
        List<RecipientRow> rows = recipients.selectBySchedules(List.of(s.getId()));
        if (!rows.isEmpty()) {
            // app_user 不受租户拦截器过滤：显式带当前租户
            Map<Long, AppUser> byId = users.selectList(new LambdaQueryWrapper<AppUser>()
                            .eq(AppUser::getTenantId, TenantContext.require())
                            .in(AppUser::getId, rows.stream().map(RecipientRow::getUserId).toList()))
                    .stream().collect(Collectors.toMap(AppUser::getId, Function.identity()));
            for (RecipientRow row : rows) {   // 按用户名排序
                AppUser u = byId.get(row.getUserId());
                if (u == null || u.getEmail() == null || u.getEmail().isBlank()) {
                    continue;
                }
                if (scopes.allowedAtScope(u, type.dataPermission(), projectId, siteId)) {
                    add(byLower, u.getEmail());
                }
            }
        }
        if (s.getExtraEmails() != null) {
            s.getExtraEmails().forEach(e -> add(byLower, e));
        }
        return new ArrayList<>(byLower.values());
    }

    private static void add(Map<String, String> byLower, String email) {
        if (email == null || email.isBlank()) {
            return;
        }
        String v = email.strip();
        byLower.putIfAbsent(v.toLowerCase(Locale.ROOT), v);
    }
}
