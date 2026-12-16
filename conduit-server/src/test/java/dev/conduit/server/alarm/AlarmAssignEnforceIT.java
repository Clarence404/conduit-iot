package dev.conduit.server.alarm;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的告警指派与候选人（V0.6-B spec 3.2、3.6、3.7）：被指派人须对告警设备有 alarm.read，否则逐条
 * ASSIGNEE_NO_ACCESS；租户级候选人只列与调用者共享 alarm.read 位置的用户；单条告警候选人范围外 404、只读模式 403；
 * 我的待处理计数随调用者 alarm.read 范围变化。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class AlarmAssignEnforceIT extends IntegrationTestBase {

    @Autowired
    AuthorizationService authorization;

    private long tenant;
    private String adminName;
    private String admin;
    private String project;
    private String siteA;
    private String siteB;
    private long ruleId;
    private long activeA;
    private long activeB;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("aae-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, project, "项目 " + project);
        siteA = unique("s");
        siteB = unique("s");
        long siteAId = site(projectId, siteA);
        long siteBId = site(projectId, siteB);
        long[] a = device(siteAId);
        long[] b = device(siteBId);
        ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', '{"offlineMinutes":5}'::jsonb) returning id
                """, Long.class, tenant, a[1]);
        activeA = alarm(a);
        activeB = alarm(b);
    }

    private long site(long projectId, String code) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, "站点 " + code);
    }

    private long[] device(long siteId) {
        TestDevice d = createDevice(tenant, "ENABLED");
        jdbc.update("update device set site_id = ? where device_key = ?", siteId, d.deviceKey());
        return new long[] {
                jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey()),
                jdbc.queryForObject("select id from product where product_key = ?", Long.class, d.productKey())};
    }

    private long alarm(long[] device) {
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, 'ACTIVE', now() - interval '1 hour') returning id
                """, Long.class, tenant, ruleId, device[1], device[0]);
    }

    /** 建一个只读角色用户并把绑定替换为给定站点上的给定角色，返回用户名。 */
    private String userOnSite(String role, String site) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        bind(username, role, site);
        return username;
    }

    private void bind(String username, String role, String site) throws Exception {
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"%s\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                        .formatted(role, project, site))).andExpect(status().isOk());
    }

    /** 建一个只读角色用户并把绑定替换为当前项目上的给定角色（项目级），返回用户名。 */
    private String userOnProject(String role) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]"
                        .formatted(role, project))).andExpect(status().isOk());
        return username;
    }

    private ResultActions getAs(String token, String path) throws Exception {
        return mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions assign(String token, String body) throws Exception {
        return mvc.perform(post("/api/v1/alarms/assign").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void assigneeWithoutAccessSkipped() throws Exception {
        String operatorName = userOnSite("OPERATOR", siteA);
        String operator = bearer(login(operatorName, TEST_PASSWORD));
        String viewerB = userOnSite("VIEWER", siteB);
        assign(operator, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(activeA, viewerB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").isEmpty())
                .andExpect(jsonPath("$.skipped[0].id").value((int) activeA))
                .andExpect(jsonPath("$.skipped[0].reason").value("ASSIGNEE_NO_ACCESS"));
        assertThat(jdbc.queryForObject("select assignee_user_id from alarm where id = ?", Long.class, activeA)).isNull();
        // 站点 B 的告警对调用者范围外：NOT_FOUND
        assign(operator, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(activeB, viewerB)).andExpect(status().isOk())
                .andExpect(jsonPath("$.skipped[0].reason").value("NOT_FOUND"));
        // 正例：指派给租户所有者
        assign(operator, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(activeA, adminName)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains((int) activeA)));
    }

    @Test
    void tenantCandidatesShareCallerScope() throws Exception {
        String operatorName = userOnSite("OPERATOR", siteA);
        String operator = bearer(login(operatorName, TEST_PASSWORD));
        String viewerB = userOnSite("VIEWER", siteB);
        getAs(operator, "/api/v1/alarms/assignees").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", hasItems(adminName, operatorName)))
                .andExpect(jsonPath("$[*].username", not(hasItem(viewerB))));
        getAs(admin, "/api/v1/alarms/assignees").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", hasItems(adminName, operatorName, viewerB)));
        // 单条告警：只列对该告警设备有 alarm.read 的用户
        getAs(operator, "/api/v1/alarms/" + activeA + "/assignees").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", hasItems(adminName, operatorName)))
                .andExpect(jsonPath("$[*].username", not(hasItem(viewerB))));
    }

    @Test
    void projectCallerSeesSiteUsersInsideProject() throws Exception {
        String callerName = userOnProject("OPERATOR");
        String caller = bearer(login(callerName, TEST_PASSWORD));
        String viewerA = userOnSite("VIEWER", siteA);
        // 另一个项目里的站点
        String otherProject = unique("p");
        long otherProjectId = jdbc.queryForObject(
                "insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, otherProject, "项目 " + otherProject);
        String otherSite = unique("s");
        site(otherProjectId, otherSite);
        String outsider = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", outsider).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                        .formatted(otherProject, otherSite))).andExpect(status().isOk());
        getAs(caller, "/api/v1/alarms/assignees").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", hasItems(adminName, callerName, viewerA)))
                .andExpect(jsonPath("$[*].username", not(hasItem(outsider))));
        // 反向：站点 A 的调用者能看到项目级绑定的用户
        String siteCaller = bearer(login(userOnSite("OPERATOR", siteA), TEST_PASSWORD));
        getAs(siteCaller, "/api/v1/alarms/assignees").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", hasItems(callerName, viewerA)))
                .andExpect(jsonPath("$[*].username", not(hasItem(outsider))));
    }

    @Test
    void candidatesOutOfScope404() throws Exception {
        String operator = bearer(login(userOnSite("OPERATOR", siteA), TEST_PASSWORD));
        getAs(operator, "/api/v1/alarms/" + activeB + "/assignees").andExpect(status().isNotFound());
        // 没有 alarm.ack 的只读成员：本站点的告警也 404（资源路径越权）
        String viewer = bearer(login(userOnSite("VIEWER", siteA), TEST_PASSWORD));
        getAs(viewer, "/api/v1/alarms/" + activeA + "/assignees").andExpect(status().isNotFound());
        getAs(viewer, "/api/v1/alarms/assignees").andExpect(status().isOk());
    }

    @Test
    void readOnlyModeRejectsCandidates() throws Exception {
        String operator = bearer(login(userOnSite("OPERATOR", siteA), TEST_PASSWORD));
        String mode = authorization.mode();
        ReflectionTestUtils.setField(authorization, "mode", "read-only");
        try {
            getAs(operator, "/api/v1/alarms/" + activeA + "/assignees").andExpect(status().isForbidden());
            getAs(admin, "/api/v1/alarms/" + activeA + "/assignees").andExpect(status().isForbidden());
            assign(admin, "{\"ids\":[%d],\"assignee\":null}".formatted(activeA)).andExpect(status().isForbidden());
            getAs(operator, "/api/v1/alarms/assignees").andExpect(status().isOk());
            getAs(operator, "/api/v1/alarms/mine/count").andExpect(status().isOk());
        } finally {
            ReflectionTestUtils.setField(authorization, "mode", mode);
        }
    }

    @Test
    void mineCountFollowsReadScope() throws Exception {
        String operatorName = userOnSite("OPERATOR", siteA);
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now() where id = ?", userId(operatorName),
                activeA);
        String operator = bearer(login(operatorName, TEST_PASSWORD));
        getAs(operator, "/api/v1/alarms/mine/count").andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1));
        // 改为只绑定站点 B：失去告警设备上的 alarm.read
        bind(operatorName, "OPERATOR", siteB);
        operator = bearer(login(operatorName, TEST_PASSWORD));
        getAs(operator, "/api/v1/alarms/mine/count").andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0));
        getAs(operator, "/api/v1/alarms?assignee=me").andExpect(jsonPath("$.total").value(0));
    }
}
