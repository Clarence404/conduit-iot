package dev.conduit.server.alarm;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下告警处理的同租户范围（V0.6-B spec 3.3、3.4、3.6）：只绑定站点 A 的 OPERATOR 对同租户站点 B 设备的告警
 * 关闭 / 重新打开逐条跳过 NOT_FOUND（告警行与时间线不变），评论 404；对站点 A 的告警可以关闭。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class AlarmWorkflowEnforceIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String project;
    private String siteA;
    private long ruleId;
    private long activeA;
    private long activeB;
    private long closedB;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("awe-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, project, "项目 " + project);
        siteA = unique("s");
        long siteAId = site(projectId, siteA);
        long siteBId = site(projectId, unique("s"));
        long[] a = device(siteAId);
        long[] b = device(siteBId);
        ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', '{"offlineMinutes":5}'::jsonb) returning id
                """, Long.class, tenant, a[1]);
        activeA = alarm(a, "ACTIVE", false);
        activeB = alarm(b, "ACTIVE", false);
        closedB = alarm(b, "RECOVERED", true);
    }

    private long site(long projectId, String code) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, "站点 " + code);
    }

    /** 在给定站点建一台设备，返回 {设备 id, 产品 id}。 */
    private long[] device(long siteId) {
        TestDevice d = createDevice(tenant, "ENABLED");
        jdbc.update("update device set site_id = ? where device_key = ?", siteId, d.deviceKey());
        return new long[] {
                jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey()),
                jdbc.queryForObject("select id from product where product_key = ?", Long.class, d.productKey())};
    }

    private long alarm(long[] device, String status, boolean closed) {
        String recovered = "RECOVERED".equals(status) ? "now()" : "null";
        String closedAt = closed ? "now()" : "null";
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, recovered_at, acked_at, acked_by_name, closed_at)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, ?, now() - interval '1 hour', %s, %s, %s, %s) returning id
                """.formatted(recovered, closedAt, closed ? "'someone'" : "null", closedAt),
                Long.class, tenant, ruleId, device[1], device[0], status);
    }

    /** 建一个只绑定站点 A 的 OPERATOR。 */
    private String operatorOnSiteA() throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"OPERATOR\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                        .formatted(project, siteA))).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private ResultActions postJson(String token, String path, String body) throws Exception {
        return mvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("select * from alarm where id = ?", id);
    }

    private int eventCount() {
        return jdbc.queryForObject("select count(*) from alarm_event where tenant_id = ?", Integer.class, tenant);
    }

    @Test
    void otherSiteInSameTenantIsOutOfScope() throws Exception {
        String operator = operatorOnSiteA();
        Map<String, Object> activeBefore = row(activeB);
        Map<String, Object> closedBefore = row(closedB);
        postJson(operator, "/api/v1/alarms/close", "{\"ids\":[%d],\"note\":\"越权关闭\"}".formatted(activeB))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").isEmpty())
                .andExpect(jsonPath("$.skipped[0].id").value((int) activeB))
                .andExpect(jsonPath("$.skipped[0].reason").value("NOT_FOUND"));
        postJson(operator, "/api/v1/alarms/reopen", "{\"ids\":[%d],\"note\":\"越权重开\"}".formatted(closedB))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").isEmpty())
                .andExpect(jsonPath("$.skipped[0].id").value((int) closedB))
                .andExpect(jsonPath("$.skipped[0].reason").value("NOT_FOUND"));
        postJson(operator, "/api/v1/alarms/" + activeB + "/comments", "{\"text\":\"越权评论\"}")
                .andExpect(status().isNotFound());
        assertThat(row(activeB)).isEqualTo(activeBefore);
        assertThat(row(closedB)).isEqualTo(closedBefore);
        assertThat(eventCount()).isZero();

        // 正例：同一用户可关闭本站点的告警
        postJson(operator, "/api/v1/alarms/close", "{\"ids\":[%d],\"note\":\"现场处理\"}".formatted(activeA))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed", contains((int) activeA)))
                .andExpect(jsonPath("$.skipped").isEmpty());
        assertThat(row(activeA).get("closed_at")).isNotNull();
        assertThat(row(activeA).get("recover_reason")).isEqualTo("MANUAL");
    }
}
