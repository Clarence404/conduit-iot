package dev.conduit.server.report;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 报表收件人在发送时的过滤（V0.6-C spec 7.2，enforce 授权模式）：账号与租户启用、邮箱非空、在计划范围上持有类型的数据权限
 * （全租户范围要求租户级持有），不看「接收告警邮件」开关，按小写去重保留首次写法（用户在前、另填在后）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class ReportRecipientsIT extends IntegrationTestBase {

    @Autowired
    ReportRecipients recipients;
    @Autowired
    ReportScheduleMapper schedules;
    @Autowired
    AuthorizationService authorization;

    private long tenant;
    private String admin;
    private String pa;
    private long paId;
    private String a1;
    private long a1Id;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("rrc-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        pa = unique("p");
        paId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目甲') returning id",
                Long.class, tenant, pa);
        a1 = unique("s");
        a1Id = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '甲一站') "
                + "returning id", Long.class, tenant, paId, a1);
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"CUSTOM_RCP_ALARM\",\"name\":\"只看告警\",\"scopeMask\":\"TENANT,PROJECT,SITE\","
                        + "\"permissions\":[\"report.read\",\"alarm.read\"]}")).andExpect(status().is2xxSuccessful());
    }

    /** 新建成员（绑定整体替换），写邮箱，返回用户名。 */
    private String member(String bindingsJson, String email) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        jdbc.update("update app_user set email = ? where username = ?", email, username);
        return username;
    }

    private String tenantMember(String role, String email) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"TENANT\"}]".formatted(role), email);
    }

    private String siteMember(String role, String email) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(role, pa, a1), email);
    }

    private long schedule(ReportType type, Long projectId, Long siteId, List<String> users, String extraSql) {
        long id = ReportTestSupport.schedule(jdbc, tenant, unique("报表"), type, "{}", projectId, siteId, null, false);
        for (String u : users) {
            jdbc.update("insert into report_schedule_recipient (tenant_id, schedule_id, user_id) values (?, ?, ?)",
                    tenant, id, userId(u));
        }
        if (extraSql != null) {
            jdbc.update("update report_schedule set extra_emails = " + extraSql + " where id = ?", id);
        }
        return id;
    }

    private List<String> emails(long scheduleId, ReportType type, Long projectId, Long siteId) {
        return TenantContext.callAs(tenant, () -> recipients.emails(schedules.selectById(scheduleId), type, projectId,
                siteId, authorization.userScopes()));
    }

    @Test
    void excludesDisabledEmptyEmailSiteOnlyAndNoDataPermission() throws Exception {
        String ok = tenantMember("VIEWER", "ok@example.com");
        String disabled = tenantMember("VIEWER", "disabled@example.com");
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", disabled);
        String noEmail = tenantMember("VIEWER", null);
        String blank = tenantMember("VIEWER", "   ");
        String siteOnly = siteMember("VIEWER", "site@example.com");
        String alarmOnly = tenantMember("CUSTOM_RCP_ALARM", "alarm@example.com");
        List<String> all = List.of(ok, disabled, noEmail, blank, siteOnly, alarmOnly);

        long deviceTenant = schedule(ReportType.DEVICE_STATUS, null, null, all, null);
        assertThat(emails(deviceTenant, ReportType.DEVICE_STATUS, null, null)).containsExactly("ok@example.com");

        // 对照：告警汇总时只有告警权限的用户在列；站点范围时只绑站点的用户在列
        long alarmTenant = schedule(ReportType.ALARM_SUMMARY, null, null, all, null);
        assertThat(emails(alarmTenant, ReportType.ALARM_SUMMARY, null, null))
                .containsExactlyInAnyOrder("ok@example.com", "alarm@example.com");
        long deviceSite = schedule(ReportType.DEVICE_STATUS, null, a1Id, all, null);
        assertThat(emails(deviceSite, ReportType.DEVICE_STATUS, paId, a1Id))
                .containsExactlyInAnyOrder("ok@example.com", "site@example.com");
    }

    @Test
    void alarmEmailSwitchIgnoredAndCaseDedup() throws Exception {
        String ops = tenantMember("VIEWER", "Ops@EXAMPLE.com");
        jdbc.update("update app_user set alarm_email_enabled = false where username = ?", ops);
        long s = schedule(ReportType.ALARM_SUMMARY, null, null, List.of(ops),
                "array['ops@example.com', 'Other@example.org', 'other@EXAMPLE.org']");
        assertThat(emails(s, ReportType.ALARM_SUMMARY, null, null)).containsExactly("Ops@EXAMPLE.com", "Other@example.org");
    }

    @Test
    void disabledTenantHasNoRecipients() throws Exception {
        String ok = tenantMember("VIEWER", "ok@example.com");
        long s = schedule(ReportType.ALARM_SUMMARY, null, null, List.of(ok), "array['extra@example.com']");
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", tenant);
        assertThat(emails(s, ReportType.ALARM_SUMMARY, null, null)).isEmpty();
    }

    /** 候选人接口与发送时同一判断（{@code UserScopes.allowedAtScope}）：只绑站点的用户不是全租户计划的候选人。 */
    @Test
    void candidatesUseSameRule() throws Exception {
        String ok = tenantMember("VIEWER", "ok@example.com");
        String siteOnly = siteMember("VIEWER", "site@example.com");
        String body = mvc.perform(get("/api/v1/report-schedules/recipients?type=DEVICE_STATUS")
                        .header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).contains(ok).doesNotContain(siteOnly);
        String site = mvc.perform(get("/api/v1/report-schedules/recipients?type=DEVICE_STATUS&scopeType=SITE&scopeCode="
                        + a1).header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(site).contains(ok).contains(siteOnly);
    }
}
