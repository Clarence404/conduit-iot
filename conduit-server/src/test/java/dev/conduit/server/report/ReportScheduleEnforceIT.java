package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的报表计划（V0.6-C spec 7.1、8）：可见性按计划范围上的 report.read（站点范围也认所属项目与租户级绑定），
 * 写操作要求范围上的 report.manage 加类型的数据权限，改范围新旧两端都要满足；收件人候选按数据权限过滤。
 * <p>每个测试用独立租户：项目 PA（站点 A1、A2）、项目 PB（站点 B1），四个计划：全租户 T、项目 PA、站点 A1、项目 PB。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class ReportScheduleEnforceIT extends IntegrationTestBase {

    @Autowired
    ObjectMapper json;

    private long tenant;
    private String admin;
    private String pa;
    private String pb;
    private String a1;
    private long sT;
    private long sPa;
    private long sA1;
    private long sPb;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("rpe-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        pa = unique("p");
        pb = unique("p");
        long paId = project(pa, "项目甲");
        long pbId = project(pb, "项目乙");
        a1 = unique("s");
        long a1Id = site(paId, a1, "甲一站");
        site(paId, unique("s"), "甲二站");
        site(pbId, unique("s"), "乙一站");
        sT = schedule("全租户日报", null, null);
        sPa = schedule("项目甲日报", paId, null);
        sA1 = schedule("甲一站日报", null, a1Id);
        sPb = schedule("项目乙日报", pbId, null);
    }

    private long project(String code, String name) {
        return jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, code, name);
    }

    private long site(long project, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, code, name);
    }

    private long schedule(String name, Long projectId, Long siteId) {
        return jdbc.queryForObject("""
                insert into report_schedule (tenant_id, scope_project_id, scope_site_id, name, type, params, frequency,
                    send_time, timezone, enabled, created_by_name, updated_by_name)
                values (?, ?, ?, ?, 'ALARM_SUMMARY', '{}', 'DAILY', '08:00', 'Asia/Shanghai', false, 'seed', 'seed')
                returning id
                """, Long.class, tenant, projectId, siteId, name);
    }

    /** 新建租户成员并整体替换其绑定，返回用户名。 */
    private String memberName(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return username;
    }

    private String member(String bindingsJson) throws Exception {
        return bearer(login(memberName(bindingsJson), TEST_PASSWORD));
    }

    private String tenantRole(String role) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"TENANT\"}]".formatted(role));
    }

    private String projectRole(String role, String project) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(role, project));
    }

    private String siteBindings(String role, String project, String site) {
        return "[{\"roleKey\":\"%s\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(role, project, site);
    }

    private void customRole(String key, String scopeMask, String permissions) throws Exception {
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"%s\",\"name\":\"报表自定义 %s\",\"scopeMask\":\"%s\",\"permissions\":%s}"
                        .formatted(key, key, scopeMask, permissions))).andExpect(status().is2xxSuccessful());
    }

    private ObjectNode body(String type, String scopeJson) throws Exception {
        ObjectNode b = json.createObjectNode();
        b.put("name", unique("报表"));
        b.put("type", type);
        b.putObject("params");
        b.set("scope", json.readTree(scopeJson));
        b.put("frequency", "DAILY");
        b.put("sendTime", "08:00");
        return b;
    }

    private ResultActions create(String token, String type, String scopeJson) throws Exception {
        return mvc.perform(post("/api/v1/report-schedules").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body(type, scopeJson).toString()));
    }

    private ResultActions update(String token, long id, String scopeJson) throws Exception {
        int version = jdbc.queryForObject("select version from report_schedule where id = ?", Integer.class, id);
        String name = jdbc.queryForObject("select name from report_schedule where id = ?", String.class, id);
        ObjectNode b = body("ALARM_SUMMARY", scopeJson);
        b.put("name", name);
        b.put("expectedVersion", version);
        return mvc.perform(put("/api/v1/report-schedules/{id}", id).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(b.toString()));
    }

    private ResultActions read(String token, String path, Object... args) throws Exception {
        return mvc.perform(get(path, args).header(HttpHeaders.AUTHORIZATION, token));
    }

    private List<String> listedNames(String token) throws Exception {
        String body = read(token, "/api/v1/report-schedules?size=100").andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.items[*].name");
    }

    private static String projectScope(String code) {
        return "{\"type\":\"PROJECT\",\"projectCode\":\"%s\"}".formatted(code);
    }

    private static final String TENANT_SCOPE = "{\"type\":\"TENANT\"}";

    @Test
    void projectAdminScope() throws Exception {
        String projectAdmin = projectRole("PROJECT_ADMIN", pa);
        create(projectAdmin, "ALARM_SUMMARY", projectScope(pa)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.permissions.manage").value(true))
                .andExpect(jsonPath("$.permissions.download").value(true));
        create(projectAdmin, "ALARM_SUMMARY", "{\"type\":\"SITE\",\"siteCode\":\"%s\"}".formatted(a1))
                .andExpect(status().isCreated());
        create(projectAdmin, "ALARM_SUMMARY", TENANT_SCOPE).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        create(projectAdmin, "ALARM_SUMMARY", projectScope(pb)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        assertThat(listedNames(projectAdmin)).contains("项目甲日报", "甲一站日报").doesNotContain("全租户日报", "项目乙日报");
        // 可管理本项目的计划，不可管理别的项目
        mvc.perform(post("/api/v1/report-schedules/{id}/enable", sPa).header(HttpHeaders.AUTHORIZATION, projectAdmin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
        mvc.perform(post("/api/v1/report-schedules/{id}/enable", sPb).header(HttpHeaders.AUTHORIZATION, projectAdmin))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/report-schedules/{id}/run", sT).header(HttpHeaders.AUTHORIZATION, projectAdmin))
                .andExpect(status().isNotFound());
    }

    @Test
    void manageWithoutDataPermission404() throws Exception {
        customRole("CUSTOM_RPT_NOALARM", "TENANT", "[\"report.read\",\"report.manage\"]");
        String noData = member("[{\"roleKey\":\"CUSTOM_RPT_NOALARM\",\"scopeType\":\"TENANT\"}]");
        create(noData, "ALARM_SUMMARY", TENANT_SCOPE).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        create(noData, "DEVICE_STATUS", TENANT_SCOPE).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        // 能看到计划，但不能管理 ALARM_SUMMARY（缺 alarm.read），视图标明
        read(noData, "/api/v1/report-schedules/{id}", sT).andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions.manage").value(false))
                .andExpect(jsonPath("$.permissions.download").value(false));
        mvc.perform(post("/api/v1/report-schedules/{id}/disable", sT).header(HttpHeaders.AUTHORIZATION, noData))
                .andExpect(status().isNotFound());
        // 补上数据权限即可创建
        customRole("CUSTOM_RPT_ALARM", "TENANT", "[\"report.read\",\"report.manage\",\"alarm.read\"]");
        String withData = member("[{\"roleKey\":\"CUSTOM_RPT_ALARM\",\"scopeType\":\"TENANT\"}]");
        create(withData, "ALARM_SUMMARY", TENANT_SCOPE).andExpect(status().isCreated());
        create(withData, "DEVICE_STATUS", TENANT_SCOPE).andExpect(status().isNotFound());
    }

    @Test
    void operatorCannotWrite() throws Exception {
        String operator = projectRole("OPERATOR", pa);
        read(operator, "/api/v1/report-schedules/{id}", sPa).andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions.manage").value(false));
        create(operator, "ALARM_SUMMARY", projectScope(pa)).andExpect(status().isForbidden());
        update(operator, sPa, projectScope(pa)).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/report-schedules/{id}", sPa).header(HttpHeaders.AUTHORIZATION, operator))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/report-schedules/{id}/run", sPa).header(HttpHeaders.AUTHORIZATION, operator))
                .andExpect(status().isNotFound());
        read(operator, "/api/v1/report-schedules/recipients?type=ALARM_SUMMARY").andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("select count(*) from report_schedule where id = ?", Integer.class, sPa)).isEqualTo(1);
    }

    @Test
    void siteUserListVisibility() throws Exception {
        String user = member(siteBindings("VIEWER", pa, a1));
        assertThat(listedNames(user)).containsExactly("甲一站日报");
        read(user, "/api/v1/report-schedules/{id}", sA1).andExpect(status().isOk());
        read(user, "/api/v1/report-schedules/{id}/runs", sA1).andExpect(status().isOk());
        for (long hidden : List.of(sT, sPa, sPb)) {
            read(user, "/api/v1/report-schedules/{id}", hidden).andExpect(status().isNotFound());
            read(user, "/api/v1/report-schedules/{id}/runs", hidden).andExpect(status().isNotFound());
        }
        // 项目用户看到项目与其站点的计划
        assertThat(listedNames(projectRole("VIEWER", pa))).containsExactlyInAnyOrder("项目甲日报", "甲一站日报");
        assertThat(listedNames(tenantRole("VIEWER"))).containsExactlyInAnyOrder("全租户日报", "项目甲日报", "甲一站日报",
                "项目乙日报");
    }

    @Test
    void recipientCandidatesFilteredByDataPermission() throws Exception {
        String tenantViewer = memberName("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"TENANT\"}]");
        jdbc.update("update app_user set email = 'v@example.com' where username = ?", tenantViewer);
        String siteViewer = memberName(siteBindings("VIEWER", pa, a1));
        customRole("CUSTOM_RPT_NOTELE", "TENANT", "[\"report.read\",\"device.read\"]");
        String noTelemetry = memberName("[{\"roleKey\":\"CUSTOM_RPT_NOTELE\",\"scopeType\":\"TENANT\"}]");
        String disabled = memberName("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"TENANT\"}]");
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", disabled);
        String body = read(admin, "/api/v1/report-schedules/recipients?type=TELEMETRY&scopeType=TENANT")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode list = json.readTree(body);
        List<String> names = list.findValuesAsText("username");
        assertThat(names).contains(tenantViewer).doesNotContain(siteViewer, noTelemetry, disabled);
        assertThat(names).isSorted();
        for (JsonNode c : list) {
            if (c.path("username").asText().equals(tenantViewer)) {
                assertThat(c.path("hasEmail").asBoolean()).isTrue();
            }
        }
        // 站点范围的 DEVICE_STATUS：站点用户与无遥测权限但有 device.read 的用户都在列
        List<String> siteNames = json.readTree(read(admin,
                        "/api/v1/report-schedules/recipients?type=DEVICE_STATUS&scopeType=SITE&scopeCode=" + a1)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .findValuesAsText("username");
        assertThat(siteNames).contains(tenantViewer, siteViewer, noTelemetry);
        // 范围对象不存在 404
        read(admin, "/api/v1/report-schedules/recipients?type=TELEMETRY&scopeType=SITE&scopeCode=no-such")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        // 最多 50 个
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 55; i++) {
            many.add(createUser(tenant, Roles.TENANT_VIEWER, false));
        }
        JsonNode capped = json.readTree(read(admin, "/api/v1/report-schedules/recipients?type=ALARM_SUMMARY")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(capped.size()).isEqualTo(50);
        assertThat(capped.findValuesAsText("username")).isSorted();
        assertThat(many).hasSize(55);
    }

    @Test
    void changeScopeRequiresBothEnds() throws Exception {
        String projectAdmin = projectRole("PROJECT_ADMIN", pa);
        // 新范围不可管：404 SCOPE_NOT_FOUND
        update(projectAdmin, sPa, projectScope(pb)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        // 旧范围不可管：计划本身 404（与计划不存在同码同句，国际化 A 起 problem 恒带码）
        update(projectAdmin, sPb, projectScope(pa)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REPORT_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("报表计划不存在: " + sPb));
        // 两端都可管：项目 → 本项目站点
        update(projectAdmin, sPa, "{\"type\":\"SITE\",\"siteCode\":\"%s\"}".formatted(a1)).andExpect(status().isOk())
                .andExpect(jsonPath("$.scope.type").value("SITE")).andExpect(jsonPath("$.scope.code").value(a1));
        assertThat(jdbc.queryForObject("select scope_project_id from report_schedule where id = ?", Long.class, sPa))
                .isNull();
    }
}
