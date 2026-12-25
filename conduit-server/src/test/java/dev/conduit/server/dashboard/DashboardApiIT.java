package dev.conduit.server.dashboard;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 仪表盘接口（V0.6-A spec 5.4，shadow 授权模式）：增删改查与复制、空板缺省、严格读取、乐观并发、名称唯一、
 * 每租户 50 个上限、范围引用阻止删除项目 / 站点、校验顺序、只读用户不能写、日志不含布局。
 * <p>每个测试用独立租户：项目 P（站点 S），租户管理员与只读成员各一。
 */
@ExtendWith(OutputCaptureExtension.class)
class DashboardApiIT extends IntegrationTestBase {

    private static final String TEXT_LAYOUT = """
            {"widgets":[{"id":"t1","type":"TEXT","x":0,"y":0,"w":6,"h":4,"config":{"text":"%s"}}]}
            """;

    private long tenant;
    private String admin;
    private String adminName;
    private String viewer;
    private String project;
    private long projectId;
    private String site;
    private long siteId;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dba-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        project = unique("p");
        projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '看板项目') returning id",
                Long.class, tenant, project);
        site = unique("s");
        siteId = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '看板站点') returning id",
                Long.class, tenant, projectId, site);
    }

    private ResultActions create(String token, String body) throws Exception {
        return mvc.perform(post("/api/v1/dashboards").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions update(String token, long id, String body) throws Exception {
        return mvc.perform(put("/api/v1/dashboards/{id}", id).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions copy(String token, long id, String body) throws Exception {
        var request = post("/api/v1/dashboards/{id}/copy", id).header(HttpHeaders.AUTHORIZATION, token);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return mvc.perform(request);
    }

    private ResultActions read(String token, String path, Object... args) throws Exception {
        return mvc.perform(get(path, args).header(HttpHeaders.AUTHORIZATION, token));
    }

    private static long id(ResultActions result) throws Exception {
        return ((Number) JsonPath.read(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id"))
                .longValue();
    }

    private long created(String body) throws Exception {
        return id(create(admin, body).andExpect(status().isCreated()));
    }

    @Test
    void createGetUpdateDelete() throws Exception {
        long id = id(create(admin, """
                {"name":"光伏总览","description":"西北电站","scope":{"projectCode":"%s"},"layout":%s}
                """.formatted(project, TEXT_LAYOUT.formatted("说明"))).andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("光伏总览"))
                .andExpect(jsonPath("$.scope.type").value("PROJECT"))
                .andExpect(jsonPath("$.scope.code").value(project))
                .andExpect(jsonPath("$.scope.name").value("看板项目"))
                .andExpect(jsonPath("$.widgetCount").value(1))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.createdByName").value(adminName))
                .andExpect(jsonPath("$.permissions").value(nullValue()))
                .andExpect(jsonPath("$.layout.settings.refresh").value("30s")));

        read(viewer, "/api/v1/dashboards/{id}", id).andExpect(status().isOk())
                .andExpect(jsonPath("$.layout.widgets[0].config.text").value("说明"))
                .andExpect(jsonPath("$.description").value("西北电站"));
        read(viewer, "/api/v1/dashboards").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].layout").value(nullValue()))
                .andExpect(jsonPath("$.items[0].widgetCount").value(1));
        read(viewer, "/api/v1/dashboards?keyword=光伏").andExpect(jsonPath("$.total").value(1));
        read(viewer, "/api/v1/dashboards?keyword=风电").andExpect(jsonPath("$.total").value(0));
        // 关键字里的 LIKE 通配符按字面匹配：「%」「_」不匹配「光伏总览」
        read(viewer, "/api/v1/dashboards?keyword={k}", "%").andExpect(jsonPath("$.total").value(0));
        read(viewer, "/api/v1/dashboards?keyword={k}", "_").andExpect(jsonPath("$.total").value(0));
        long literal = created("{\"name\":\"达标率 100%_\\\\\"}");
        read(viewer, "/api/v1/dashboards?keyword={k}", "100%_\\").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value((int) literal));
        mvc.perform(delete("/api/v1/dashboards/{id}", literal).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());

        // 站点范围
        update(admin, id, """
                {"name":"站点看板","scope":{"siteCode":"%s"},"layout":{"widgets":[]},"expectedVersion":1}
                """.formatted(site)).andExpect(status().isOk())
                .andExpect(jsonPath("$.scope.type").value("SITE"))
                .andExpect(jsonPath("$.scope.code").value(site))
                .andExpect(jsonPath("$.version").value(2));
        assertThat(jdbc.queryForObject("select scope_site_id from dashboard where id = ?", Long.class, id)).isEqualTo(siteId);

        // 项目范围 → 全租户，并清除说明：两列都被显式置空（不受 MyBatis-Plus NOT_NULL 更新策略影响）
        update(admin, id, """
                {"name":"全租户看板","scope":{"projectCode":"%s"},"description":"临时","layout":{"widgets":[]},"expectedVersion":2}
                """.formatted(project)).andExpect(status().isOk());
        update(admin, id, """
                {"name":"全租户看板","scope":{"type":"TENANT"},"layout":{"widgets":[]},"expectedVersion":3}
                """).andExpect(status().isOk())
                .andExpect(jsonPath("$.scope.type").value("TENANT"))
                .andExpect(jsonPath("$.scope.code").value(nullValue()))
                .andExpect(jsonPath("$.description").value(nullValue()))
                .andExpect(jsonPath("$.widgetCount").value(0))
                .andExpect(jsonPath("$.version").value(4));
        var row = jdbc.queryForMap("select scope_project_id, scope_site_id, description, version from dashboard where id = ?", id);
        assertThat(row.get("scope_project_id")).isNull();
        assertThat(row.get("scope_site_id")).isNull();
        assertThat(row.get("description")).isNull();
        assertThat(row.get("version")).isEqualTo(4);

        mvc.perform(delete("/api/v1/dashboards/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());
        read(admin, "/api/v1/dashboards/{id}", id).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/dashboards/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
    }

    @Test
    void emptyLayoutDefaults() throws Exception {
        long id = created("{\"name\":\"空板\"}");
        read(admin, "/api/v1/dashboards/{id}", id).andExpect(status().isOk())
                .andExpect(jsonPath("$.scope.type").value("TENANT"))
                .andExpect(jsonPath("$.widgetCount").value(0))
                .andExpect(jsonPath("$.layout.schema").value(1))
                .andExpect(jsonPath("$.layout.settings.timeRange.preset").value("24h"))
                .andExpect(jsonPath("$.layout.settings.refresh").value("30s"))
                .andExpect(jsonPath("$.layout.widgets").isEmpty());
    }

    @Test
    void unknownRequestFieldRejected() throws Exception {
        create(admin, "{\"name\":\"拼错\",\"layuot\":{}}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        create(admin, "{\"name\":\"拼错\",\"scope\":{\"project\":\"%s\"}}".formatted(project))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        long id = created("{\"name\":\"原板\"}");
        update(admin, id, "{\"name\":\"原板\",\"scope\":{\"type\":\"TENANT\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":1,\"version\":1}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        copy(admin, id, "{\"title\":\"副本\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        assertThat(jdbc.queryForObject("select count(*) from dashboard where tenant_id = ?", Integer.class, tenant)).isEqualTo(1);
    }

    @Test
    void versionConflictCarriesVersionAndUpdater() throws Exception {
        long id = created("{\"name\":\"并发\"}");
        update(admin, id, "{\"name\":\"并发\",\"scope\":{\"type\":\"TENANT\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":1}").andExpect(status().isOk());
        update(admin, id, "{\"name\":\"并发 2\",\"scope\":{\"type\":\"TENANT\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":1}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DASHBOARD_VERSION_CONFLICT"))
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.updatedByName").value(adminName));
        assertThat(jdbc.queryForObject("select name from dashboard where id = ?", String.class, id)).isEqualTo("并发");
    }

    @Test
    void nameExistsConflict() throws Exception {
        created("{\"name\":\"同名\"}");
        create(admin, "{\"name\":\" 同名 \"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DASHBOARD_NAME_EXISTS"));
        long other = created("{\"name\":\"另一个\"}");
        update(admin, other, "{\"name\":\"同名\",\"scope\":{\"type\":\"TENANT\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":1}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DASHBOARD_NAME_EXISTS"));
        // 改成自己的原名不算重名
        update(admin, other, "{\"name\":\"另一个\",\"scope\":{\"type\":\"TENANT\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":1}").andExpect(status().isOk());
        long source = created("{\"name\":\"源\"}");
        copy(admin, source, "{\"name\":\"同名\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DASHBOARD_NAME_EXISTS"));
    }

    @Test
    void fiftyPerTenant() throws Exception {
        for (int i = 1; i <= 49; i++) {
            jdbc.update("insert into dashboard (tenant_id, name, layout, created_by_name, updated_by_name) "
                    + "values (?, ?, '{\"schema\":1,\"widgets\":[]}'::jsonb, 'seed', 'seed')", tenant, "看板 " + i);
        }
        long fiftieth = created("{\"name\":\"第五十个\"}");
        create(admin, "{\"name\":\"第五十一个\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_DASHBOARDS"));
        copy(admin, fiftieth, null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_DASHBOARDS"));
        assertThat(jdbc.queryForObject("select count(*) from dashboard where tenant_id = ?", Integer.class, tenant)).isEqualTo(50);
    }

    @Test
    void copyKeepsScopeAndLayout() throws Exception {
        long source = created("""
                {"name":"源看板","description":"说明","scope":{"siteCode":"%s"},"layout":%s}
                """.formatted(site, TEXT_LAYOUT.formatted("照抄")));
        long first = id(copy(admin, source, null).andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("源看板 副本"))
                .andExpect(jsonPath("$.scope.type").value("SITE"))
                .andExpect(jsonPath("$.scope.code").value(site))
                .andExpect(jsonPath("$.description").value("说明"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.layout.widgets[0].config.text").value("照抄")));
        assertThat(first).isNotEqualTo(source);
        copy(admin, source, "{}").andExpect(status().isCreated()).andExpect(jsonPath("$.name").value("源看板 副本 2"));
        copy(admin, source, "{\"name\":\"指定名称\"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("指定名称"));
        copy(admin, 999_999_999L, null).andExpect(status().isNotFound());
    }

    @Test
    void scopeInUseBlocksProjectAndSiteDelete() throws Exception {
        String lonely = unique("p");
        jdbc.update("insert into project (tenant_id, code, name) values (?, ?, '空项目')", tenant, lonely);
        long onProject = created("{\"name\":\"项目看板\",\"scope\":{\"projectCode\":\"%s\"}}".formatted(lonely));
        long onSite = created("{\"name\":\"站点看板\",\"scope\":{\"siteCode\":\"%s\"}}".formatted(site));
        mvc.perform(delete("/api/v1/projects/{code}", lonely).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCOPE_IN_USE"))
                .andExpect(jsonPath("$.detail").value("有 1 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除"));
        mvc.perform(delete("/api/v1/sites/{code}", site).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCOPE_IN_USE"));
        mvc.perform(delete("/api/v1/dashboards/{id}", onProject).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/dashboards/{id}", onSite).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/projects/{code}", lonely).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/sites/{code}", site).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());
    }

    @Test
    void validationOrder() throws Exception {
        String badLayout = "{\"widgets\":[{\"id\":\"x\",\"type\":\"NOPE\",\"x\":0,\"y\":0,\"w\":2,\"h\":2,\"config\":{}}]}";
        // 字段错（名称为空）+ 范围错 → 400
        create(admin, "{\"name\":\"\",\"scope\":{\"projectCode\":\"no-such\"}}").andExpect(status().isBadRequest());
        // 范围错 + 布局错 → 404 SCOPE_NOT_FOUND
        create(admin, "{\"name\":\"顺序\",\"scope\":{\"projectCode\":\"no-such\"},\"layout\":%s}".formatted(badLayout))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        create(admin, "{\"name\":\"顺序\",\"scope\":{\"siteCode\":\"no-such\"}}")
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("SCOPE_NOT_FOUND"));
        // 项目与站点同时给 → 字段 400
        create(admin, "{\"name\":\"顺序\",\"scope\":{\"projectCode\":\"%s\",\"siteCode\":\"%s\"}}".formatted(project, site))
                .andExpect(status().isBadRequest());
        // 布局错 + 版本错 → 400
        long id = created("{\"name\":\"顺序\"}");
        update(admin, id, "{\"name\":\"顺序\",\"scope\":{\"type\":\"TENANT\"},\"layout\":%s,\"expectedVersion\":9}".formatted(badLayout))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_LAYOUT"))
                .andExpect(jsonPath("$.path").value("widgets[0].type"));
        // 版本错 + 名称重复 → 409 版本
        created("{\"name\":\"占用\"}");
        update(admin, id, "{\"name\":\"占用\",\"scope\":{\"type\":\"TENANT\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":9}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DASHBOARD_VERSION_CONFLICT"));
        // 修改漏传范围（或给空对象）→ 400 INVALID_REQUEST，path scope：不会静默改成全租户
        update(admin, id, "{\"name\":\"顺序\",\"layout\":{\"widgets\":[]},\"expectedVersion\":1}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("scope"));
        update(admin, id, "{\"name\":\"顺序\",\"scope\":{},\"layout\":{\"widgets\":[]},\"expectedVersion\":1}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.path").value("scope"));
        update(admin, id, "{\"name\":\"顺序\",\"scope\":{\"type\":\"TENANT\",\"projectCode\":\"%s\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":1}"
                .formatted(project)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.path").value("scope"));
        update(admin, id, "{\"name\":\"顺序\",\"scope\":{\"type\":\"ASSET\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":1}")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.path").value("scope.type"));
        assertThat(jdbc.queryForObject("select version from dashboard where id = ?", Integer.class, id)).isEqualTo(1);
        // 修改缺 expectedVersion、名称过长、说明过长 → 400
        update(admin, id, "{\"name\":\"顺序\",\"scope\":{\"type\":\"TENANT\"},\"layout\":{\"widgets\":[]}}")
                .andExpect(status().isBadRequest());
        create(admin, "{\"name\":\"%s\"}".formatted("长".repeat(65))).andExpect(status().isBadRequest());
        create(admin, "{\"name\":\"说明过长\",\"description\":\"%s\"}".formatted("x".repeat(257)))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("select count(*) from dashboard where tenant_id = ?", Integer.class, tenant)).isEqualTo(2);
    }

    @Test
    void viewerCannotWrite() throws Exception {
        create(viewer, "{\"name\":\"只读\"}").andExpect(status().isForbidden());
        long id = created("{\"name\":\"管理员的\"}");
        update(viewer, id, "{\"name\":\"改名\",\"scope\":{\"type\":\"TENANT\"},\"layout\":{\"widgets\":[]},\"expectedVersion\":1}").andExpect(status().isForbidden());
        copy(viewer, id, null).andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/dashboards/{id}", id).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isForbidden());
        read(viewer, "/api/v1/dashboards/{id}", id).andExpect(status().isOk());
    }

    @Test
    void logOmitsLayout(CapturedOutput output) throws Exception {
        String marker = "MARKER" + unique("m");
        long id = created("{\"name\":\"日志看板\",\"layout\":%s}".formatted(TEXT_LAYOUT.formatted(marker)));
        update(admin, id, "{\"name\":\"日志看板\",\"scope\":{\"type\":\"TENANT\"},\"layout\":%s,\"expectedVersion\":1}".formatted(TEXT_LAYOUT.formatted(marker)))
                .andExpect(status().isOk());
        long copied = id(copy(admin, id, null).andExpect(status().isCreated()));
        mvc.perform(delete("/api/v1/dashboards/{id}", copied).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());
        assertThat(output).contains("Dashboard created: id=" + id).contains("Dashboard updated: id=" + id)
                .contains("Dashboard copied: id=" + copied).contains("Dashboard deleted: id=" + copied)
                .contains("operator=" + adminName);
        assertThat(output.getAll()).doesNotContain(marker);
    }

    /** 布局重叠：400 LAYOUT_OVERLAP，英文 detail 不含中文，path 属性不变（国际化 A）。 */
    @Test
    void layoutErrorEnglish() throws Exception {
        String body = """
                {"name":"重叠","scope":{"type":"TENANT"},"layout":{"widgets":[
                  {"id":"a","type":"TEXT","x":0,"y":0,"w":6,"h":4,"config":{"text":"1"}},
                  {"id":"b","type":"TEXT","x":1,"y":1,"w":6,"h":4,"config":{"text":"2"}}]}}
                """;
        for (String[] expected : new String[][]{
                {"zh-CN", "布局不合法：widgets[1] 组件与 widgets[0] 重叠"},
                {"en", "Invalid layout: widgets[1] overlaps widgets[0]"}}) {
            mvc.perform(post("/api/v1/dashboards").header(HttpHeaders.AUTHORIZATION, admin)
                            .header(HttpHeaders.ACCEPT_LANGUAGE, expected[0])
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("LAYOUT_OVERLAP"))
                    .andExpect(jsonPath("$.path").value("widgets[1]"))
                    .andExpect(jsonPath("$.detail").value(expected[1]));
        }
    }
}
