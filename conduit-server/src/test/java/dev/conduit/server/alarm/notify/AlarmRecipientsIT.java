package dev.conduit.server.alarm.notify;

import dev.conduit.server.alarm.notify.AlarmRecipients.Recipient;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的告警邮件收件人（V0.5-B spec 5.3、8）：对设备所在站点有 alarm.read、账号启用、已填邮箱、开关打开的用户收到；
 * 范围外、撤销绑定、停用账号、关开关、没填邮箱各自不收；规则另填的邮箱与用户邮箱按小写去重、保留首次出现的写法。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class AlarmRecipientsIT extends IntegrationTestBase {

    @Autowired
    AlarmRecipients recipients;

    private long tenant;
    private String admin;
    private String project;
    private String site1;
    private String site2;
    private long deviceId;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("arc-");
        // 未接管的租户管理员按兼容规则有租户级 alarm.read，但没填邮箱，不会出现在结果里
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, project, "项目");
        site1 = unique("s");
        site2 = unique("s");
        long site1Id = site(projectId, site1);
        site(projectId, site2);
        TestDevice d = createDevice(tenant, "ENABLED");
        jdbc.update("update device set site_id = ? where device_key = ?", site1Id, d.deviceKey());
        deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    private long site(long projectId, String code) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, "站点 " + code);
    }

    /** 新建一个只读用户，按站点绑定 VIEWER，并设邮箱。 */
    private String viewerAt(String site, String email) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        bind(username, "[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(project, site));
        jdbc.update("update app_user set email = ? where username = ?", email, username);
        return username;
    }

    private void bind(String username, String json) throws Exception {
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(json)).andExpect(status().isOk());
    }

    @Test
    void recipientsExcludeRevokedDisabledAndOptedOut() throws Exception {
        String english = viewerAt(site1, "In.Scope@Example.test");
        jdbc.update("update app_user set locale = 'en' where username = ?", english);
        viewerAt(site2, "other-site@example.test");
        String revoked = viewerAt(site1, "revoked@example.test");
        bind(revoked, "[]");
        String disabled = viewerAt(site1, "disabled@example.test");
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", disabled);
        String optedOut = viewerAt(site1, "opted-out@example.test");
        jdbc.update("update app_user set alarm_email_enabled = false where username = ?", optedOut);
        viewerAt(site1, null);

        List<Recipient> to = recipients.emails(tenant, deviceId, List.of("in.scope@example.test", "ops@example.test",
                "OPS@example.test"), "zh-CN");

        // 语言：用户按自己的，另填邮箱按规则创建人的；同一地址既是用户又被另填时按用户
        assertThat(to).containsExactly(new Recipient("In.Scope@Example.test", "en"),
                new Recipient("ops@example.test", "zh-CN"));
    }

    @Test
    void tenantWideAndProjectBindingsReceive() throws Exception {
        String tenantWide = createUser(tenant, Roles.TENANT_VIEWER, false);
        bind(tenantWide, "[{\"roleKey\":\"VIEWER\",\"scopeType\":\"TENANT\"}]");
        jdbc.update("update app_user set email = 'tenant-wide@example.test' where username = ?", tenantWide);
        String projectWide = createUser(tenant, Roles.TENANT_VIEWER, false);
        bind(projectWide, "[{\"roleKey\":\"VIEWER\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(project));
        jdbc.update("update app_user set email = 'project@example.test' where username = ?", projectWide);

        assertThat(recipients.emails(tenant, deviceId, List.of(), null)).extracting(Recipient::email)
                .containsExactlyInAnyOrder("tenant-wide@example.test", "project@example.test");
    }

    @Test
    void disabledTenantHasNoRecipients() throws Exception {
        viewerAt(site1, "in@example.test");
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", tenant);
        assertThat(recipients.emails(tenant, deviceId, List.of("ops@example.test"), null)).isEmpty();
    }
}
