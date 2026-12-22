package dev.conduit.server.report;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 报表收件人在 shadow 授权模式下（V0.6-C spec 7.2）：租户内启用且已填邮箱的用户全部在列（不论角色与范围），
 * 停用、无邮箱、其他租户的用户不在列。
 */
class ReportRecipientsShadowIT extends IntegrationTestBase {

    @Autowired
    ReportRecipients recipients;
    @Autowired
    ReportScheduleMapper schedules;
    @Autowired
    AuthorizationService authorization;

    private String user(long tenant, String role, String email) {
        String u = createUser(tenant, role, false);
        jdbc.update("update app_user set email = ? where username = ?", email, u);
        return u;
    }

    @Test
    void activeUsersWithEmailAllListed() {
        long tenant = createTenant("rrs-");
        long other = createTenant("rrs-");
        String admin = user(tenant, Roles.TENANT_ADMIN, "admin@example.com");
        String viewer = user(tenant, Roles.TENANT_VIEWER, "viewer@example.com");
        jdbc.update("update app_user set alarm_email_enabled = false where username = ?", viewer);
        String disabled = user(tenant, Roles.TENANT_VIEWER, "disabled@example.com");
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", disabled);
        String noEmail = user(tenant, Roles.TENANT_VIEWER, null);
        String foreign = user(other, Roles.TENANT_ADMIN, "foreign@example.com");
        long site = jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenant);
        long project = jdbc.queryForObject("select project_id from site where id = ?", Long.class, site);
        for (ReportType type : ReportType.values()) {
            long s = ReportTestSupport.schedule(jdbc, tenant, unique("报表"), type, "{}", null, null, null, false);
            for (String u : List.of(admin, viewer, disabled, noEmail, foreign)) {
                jdbc.update("insert into report_schedule_recipient (tenant_id, schedule_id, user_id) values (?, ?, ?)",
                        tenant, s, userId(u));
            }
            assertThat(TenantContext.callAs(tenant, () -> recipients.emails(schedules.selectById(s), type, null, null,
                    authorization.userScopes()))).as("%s tenant", type)
                    .containsExactlyInAnyOrder("admin@example.com", "viewer@example.com");
            assertThat(TenantContext.callAs(tenant, () -> recipients.emails(schedules.selectById(s), type, project,
                    site, authorization.userScopes()))).as("%s site", type)
                    .containsExactlyInAnyOrder("admin@example.com", "viewer@example.com");
        }
    }
}
