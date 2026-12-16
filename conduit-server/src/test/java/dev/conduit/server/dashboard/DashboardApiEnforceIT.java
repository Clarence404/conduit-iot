package dev.conduit.server.dashboard;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的仪表盘（V0.6-A spec 5.5）：可见性按仪表盘范围上的 dashboard.read 判断（站点范围也认所属项目与租户级绑定，
 * 只有站点授权的用户看不到项目级与全租户仪表盘），写操作按 dashboard.manage，修改范围新旧两端都要满足，复制要求源可读、目标可管。
 * <p>每个测试用独立租户：项目 PA（站点 A1、A2）、项目 PB（站点 B1），六个仪表盘：全租户 T、项目 PA、站点 A1、站点 A2、项目 PB、站点 B1。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class DashboardApiEnforceIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String pa;
    private String pb;
    private String a1;
    private String a2;
    private String b1;
    private long dT;
    private long dPa;
    private long dA1;
    private long dA2;
    private long dPb;
    private long dB1;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dbe-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        pa = unique("p");
        pb = unique("p");
        long paId = project(pa, "项目甲");
        long pbId = project(pb, "项目乙");
        a1 = unique("s");
        a2 = unique("s");
        b1 = unique("s");
        long a1Id = site(paId, a1, "甲一站");
        long a2Id = site(paId, a2, "甲二站");
        long b1Id = site(pbId, b1, "乙一站");
        dT = dashboard("全租户看板", null, null);
        dPa = dashboard("项目甲看板", paId, null);
        dA1 = dashboard("甲一站看板", null, a1Id);
        dA2 = dashboard("甲二站看板", null, a2Id);
        dPb = dashboard("项目乙看板", pbId, null);
        dB1 = dashboard("乙一站看板", null, b1Id);
    }

    private long project(String code, String name) {
        return jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, code, name);
    }

    private long site(long project, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, code, name);
    }

    private long dashboard(String name, Long projectId, Long siteId) {
        return jdbc.queryForObject("""
                insert into dashboard (tenant_id, scope_project_id, scope_site_id, name, layout, created_by_name, updated_by_name)
                values (?, ?, ?, ?, '{"schema":1,"settings":{"timeRange":{"preset":"24h"},"refresh":"30s"},"widgets":[]}'::jsonb,
                        'seed', 'seed') returning id
                """, Long.class, tenant, projectId, siteId, name);
    }

    /** 新建租户成员并整体替换其绑定，返回令牌。 */
    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private String tenantRole(String role) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"TENANT\"}]".formatted(role));
    }

    private String projectRole(String role, String project) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(role, project));
    }

    private String siteRole(String role, String project, String site) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(role, project, site));
    }

    private void customRole(String key, String scopeMask, String permissions) throws Exception {
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"%s\",\"name\":\"看板自定义 %s\",\"scopeMask\":\"%s\",\"permissions\":%s}"
                        .formatted(key, key, scopeMask, permissions))).andExpect(status().is2xxSuccessful());
    }

    private ResultActions read(String token, String path, Object... args) throws Exception {
        return mvc.perform(get(path, args).header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions create(String token, String scope) throws Exception {
        return mvc.perform(post("/api/v1/dashboards").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"%s\",\"scope\":%s}".formatted(unique("新看板"), scope)));
    }

    private ResultActions update(String token, long id, String scope) throws Exception {
        int version = jdbc.queryForObject("select version from dashboard where id = ?", Integer.class, id);
        String name = jdbc.queryForObject("select name from dashboard where id = ?", String.class, id);
        return mvc.perform(put("/api/v1/dashboards/{id}", id).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"%s\",\"scope\":%s,\"layout\":{\"widgets\":[]},\"expectedVersion\":%d}"
                        .formatted(name, scope, version)));
    }

    private ResultActions copy(String token, long id) throws Exception {
        return mvc.perform(post("/api/v1/dashboards/{id}/copy", id).header(HttpHeaders.AUTHORIZATION, token));
    }

    private List<String> listedNames(String token) throws Exception {
        String body = read(token, "/api/v1/dashboards?size=100").andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, "$.items[*].name");
    }

    private static int id(long value) {
        return (int) value;
    }

    @Test
    void builtinRolesReadAndManage() throws Exception {
        for (String role : List.of("TENANT_OWNER", "TENANT_ADMIN")) {
            String token = tenantRole(role);
            // 租户级：六个种子仪表盘全部可见（上一轮所有者建的全租户看板也在列表里）
            assertThat(listedNames(token)).as(role).contains("全租户看板", "项目甲看板", "甲一站看板", "甲二站看板",
                    "项目乙看板", "乙一站看板");
            read(token, "/api/v1/dashboards/{id}", dT).andExpect(status().isOk())
                    .andExpect(jsonPath("$.permissions", containsInAnyOrder("dashboard.read", "dashboard.manage")));
            create(token, "{}").andExpect(status().isCreated());
        }
        String projectAdmin = projectRole("PROJECT_ADMIN", pa);
        assertThat(listedNames(projectAdmin)).containsExactlyInAnyOrder("项目甲看板", "甲一站看板", "甲二站看板");
        create(projectAdmin, "{\"projectCode\":\"%s\"}".formatted(pa)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.permissions", containsInAnyOrder("dashboard.read", "dashboard.manage")));
        create(projectAdmin, "{}").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        for (String token : List.of(projectRole("OPERATOR", pa), tenantRole("VIEWER"))) {
            read(token, "/api/v1/dashboards/{id}", dPa).andExpect(status().isOk())
                    .andExpect(jsonPath("$.permissions", containsInAnyOrder("dashboard.read")));
            create(token, "{\"projectCode\":\"%s\"}".formatted(pa)).andExpect(status().isForbidden());
            update(token, dPa, "{\"projectCode\":\"%s\"}".formatted(pa)).andExpect(status().isNotFound());
            copy(token, dPa).andExpect(status().isNotFound());
            mvc.perform(delete("/api/v1/dashboards/{id}", dPa).header(HttpHeaders.AUTHORIZATION, token))
                    .andExpect(status().isNotFound());
        }
        assertThat(jdbc.queryForObject("select count(*) from dashboard where id = ?", Integer.class, dPa)).isEqualTo(1);
    }

    @Test
    void siteUserSeesOnlySiteDashboards() throws Exception {
        String user = siteRole("VIEWER", pa, a1);
        assertThat(listedNames(user)).containsExactly("甲一站看板");
        read(user, "/api/v1/dashboards/{id}", dA1).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id(dA1)));
        for (long hidden : List.of(dT, dPa, dA2, dPb, dB1)) {
            read(user, "/api/v1/dashboards/{id}", hidden).andExpect(status().isNotFound());
        }
    }

    @Test
    void projectUserSeesProjectAndItsSiteDashboards() throws Exception {
        String user = projectRole("VIEWER", pa);
        assertThat(listedNames(user)).containsExactlyInAnyOrder("项目甲看板", "甲一站看板", "甲二站看板");
        read(user, "/api/v1/dashboards?keyword=甲一").andExpect(jsonPath("$.total").value(1));
        for (long hidden : List.of(dT, dPb, dB1)) {
            read(user, "/api/v1/dashboards/{id}", hidden).andExpect(status().isNotFound());
        }
        // 项目绑定 + 另一项目的站点绑定：两组都可见
        String mixed = member("""
                [{"roleKey":"VIEWER","scopeType":"PROJECT","projectCode":"%s"},
                 {"roleKey":"VIEWER","scopeType":"SITE","projectCode":"%s","siteCode":"%s"}]
                """.formatted(pa, pb, b1));
        assertThat(listedNames(mixed)).containsExactlyInAnyOrder("项目甲看板", "甲一站看板", "甲二站看板", "乙一站看板");
    }

    @Test
    void siteManagerCannotCreateProjectDashboard() throws Exception {
        customRole("CUSTOM_DASH_SITE", "PROJECT,SITE", "[\"dashboard.read\",\"dashboard.manage\"]");
        String user = siteRole("CUSTOM_DASH_SITE", pa, a1);
        // project 表谓词放行「含授权站点的项目」：编码查得到，仍须在项目上持有 dashboard.manage
        create(user, "{\"projectCode\":\"%s\"}".formatted(pa)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        create(user, "{}").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        create(user, "{\"siteCode\":\"%s\"}".formatted(a2)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        create(user, "{\"siteCode\":\"%s\"}".formatted(a1)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.scope.type").value("SITE"))
                .andExpect(jsonPath("$.scope.code").value(a1));
    }

    @Test
    void changingScopeNeedsBothEnds() throws Exception {
        String user = projectRole("PROJECT_ADMIN", pa);
        // 旧范围不可管：仪表盘本身 404
        update(user, dPb, "{\"projectCode\":\"%s\"}".formatted(pa)).andExpect(status().isNotFound());
        // 新范围不可管：SCOPE_NOT_FOUND
        update(user, dPa, "{\"projectCode\":\"%s\"}".formatted(pb)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        update(user, dPa, "{\"type\":\"TENANT\"}").andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        update(user, dA1, "{\"siteCode\":\"%s\"}".formatted(b1)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        assertThat(jdbc.queryForObject("select scope_project_id is not null from dashboard where id = ?", Boolean.class, dPa))
                .isTrue();
        // 两端都在项目甲内
        update(user, dPa, "{\"siteCode\":\"%s\"}".formatted(a1)).andExpect(status().isOk())
                .andExpect(jsonPath("$.scope.type").value("SITE"));
        update(user, dA2, "{\"projectCode\":\"%s\"}".formatted(pa)).andExpect(status().isOk())
                .andExpect(jsonPath("$.scope.type").value("PROJECT"));
    }

    @Test
    void copyNeedsReadOnSourceAndManageOnTarget() throws Exception {
        String user = member("""
                [{"roleKey":"VIEWER","scopeType":"TENANT"},
                 {"roleKey":"PROJECT_ADMIN","scopeType":"PROJECT","projectCode":"%s"}]
                """.formatted(pa));
        copy(user, dPa).andExpect(status().isCreated()).andExpect(jsonPath("$.name").value("项目甲看板 副本"));
        copy(user, dA1).andExpect(status().isCreated()).andExpect(jsonPath("$.scope.code").value(a1));
        // 源可读、目标范围（照抄源范围）不可管
        copy(user, dT).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        copy(user, dPb).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        // 源不可读：只有 dashboard.manage 的自定义角色
        customRole("CUSTOM_DASH_MANAGE", "PROJECT,SITE", "[\"dashboard.manage\"]");
        String manageOnly = projectRole("CUSTOM_DASH_MANAGE", pa);
        copy(manageOnly, dPa).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select count(*) from dashboard where tenant_id = ?", Integer.class, tenant)).isEqualTo(8);
    }

    @Test
    void manageOnlyCustomRole() throws Exception {
        customRole("CUSTOM_DASH_MANAGE", "PROJECT,SITE", "[\"dashboard.manage\"]");
        String user = projectRole("CUSTOM_DASH_MANAGE", pa);
        read(user, "/api/v1/dashboards").andExpect(status().isForbidden());
        read(user, "/api/v1/dashboards/{id}", dPa).andExpect(status().isNotFound());
        update(user, dPa, "{\"projectCode\":\"%s\"}".formatted(pa)).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id(dPa)))
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.permissions", containsInAnyOrder("dashboard.manage")));
        update(user, dPb, "{\"projectCode\":\"%s\"}".formatted(pb)).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/dashboards/{id}", dA1).header(HttpHeaders.AUTHORIZATION, user))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/dashboards/{id}", dB1).header(HttpHeaders.AUTHORIZATION, user))
                .andExpect(status().isNotFound());
    }
}
