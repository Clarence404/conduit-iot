package dev.conduit.server.organization;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** B1 组织 API：完整层级、设备归属、层级保护和租户隔离。 */
class OrganizationApiIT extends IntegrationTestBase {
    private String auth;

    @BeforeEach
    void login() throws Exception {
        auth = bearer(loginAsAdmin());
    }

    @Test
    void createsHierarchyAssignsDeviceAndProtectsDependencies() throws Exception {
        postJson("/api/v1/customers", """
                {"code":"customer-a","name":"客户 A","status":"ACTIVE"}
                """).andExpect(status().isCreated());
        postJson("/api/v1/projects", """
                {"code":"project-a","name":"项目 A","customerCode":"customer-a","status":"ACTIVE"}
                """).andExpect(status().isCreated());
        postJson("/api/v1/sites", """
                {"code":"site-a","name":"站点 A","projectCode":"project-a","timezone":"Asia/Shanghai","status":"ACTIVE"}
                """).andExpect(status().isCreated());
        postJson("/api/v1/assets", """
                {"code":"asset-root","name":"配电房","siteCode":"site-a","type":"ROOM","status":"ACTIVE"}
                """).andExpect(status().isCreated());
        postJson("/api/v1/assets", """
                {"code":"asset-child","name":"配电柜","siteCode":"site-a","parentCode":"asset-root","type":"CABINET","status":"ACTIVE"}
                """).andExpect(status().isCreated());

        String productBody = postJson("/api/v1/products", "{\"name\":\"组织测试产品\"}")
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        String productKey = JsonPath.read(productBody, "$.productKey");
        String deviceBody = postJson("/api/v1/devices", """
                {"productKey":"%s","name":"组织测试设备","siteCode":"site-a","assetCode":"asset-child"}
                """.formatted(productKey)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String deviceKey = JsonPath.read(deviceBody, "$.device.deviceKey");

        mvc.perform(get("/api/v1/devices/{key}/assignment", deviceKey).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.siteCode").value("site-a"))
                .andExpect(jsonPath("$.assetCode").value("asset-child"));

        mvc.perform(delete("/api/v1/assets/asset-child").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/v1/sites/site-a").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/v1/projects/project-a").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/v1/customers/customer-a").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict());
    }

    @Test
    void rejectsAssetCycleInvalidTimezoneAndOtherTenantResources() throws Exception {
        postJson("/api/v1/projects", """
                {"code":"project-cycle","name":"项目","status":"ACTIVE"}
                """).andExpect(status().isCreated());
        postJson("/api/v1/sites", """
                {"code":"bad-timezone","name":"错误时区","projectCode":"project-cycle","timezone":"Mars/Base","status":"ACTIVE"}
                """).andExpect(status().isBadRequest());
        postJson("/api/v1/sites", """
                {"code":"site-cycle","name":"站点","projectCode":"project-cycle","timezone":"UTC","status":"ACTIVE"}
                """).andExpect(status().isCreated());
        postJson("/api/v1/assets", """
                {"code":"parent-a","name":"A","siteCode":"site-cycle","status":"ACTIVE"}
                """).andExpect(status().isCreated());
        postJson("/api/v1/assets", """
                {"code":"child-b","name":"B","siteCode":"site-cycle","parentCode":"parent-a","status":"ACTIVE"}
                """).andExpect(status().isCreated());
        putJson("/api/v1/assets/parent-a", """
                {"code":"parent-a","name":"A","siteCode":"site-cycle","parentCode":"child-b","status":"ACTIVE"}
                """).andExpect(status().isConflict());

        long other = createTenant("org-api-");
        jdbc.update("insert into customer (tenant_id, code, name) values (?, 'foreign-customer', 'foreign')", other);
        mvc.perform(get("/api/v1/customers").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code == 'foreign-customer')]").isEmpty());
    }

    @Test
    void defaultProjectAndSiteCannotBeDeleted() throws Exception {
        long tenantId = defaultTenantId();
        jdbc.update("update project set customer_id = null where tenant_id = ?", tenantId);
        jdbc.update("delete from customer where tenant_id = ?", tenantId);
        mvc.perform(get("/api/v1/projects").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code == 'default')]").isNotEmpty());
        mvc.perform(get("/api/v1/assets").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
        mvc.perform(delete("/api/v1/projects/default").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict());
        mvc.perform(delete("/api/v1/sites/default").header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict());
    }

    /** V0.6-A：被仪表盘引用为范围的项目 / 站点不能删除（409 SCOPE_IN_USE，带引用数），解除引用后可删。 */
    @Test
    void dashboardScopeBlocksProjectAndSiteDelete() throws Exception {
        String project = unique("p");
        String site = unique("s");
        String other = unique("p");
        postJson("/api/v1/projects", "{\"code\":\"%s\",\"name\":\"看板项目\",\"status\":\"ACTIVE\"}".formatted(project))
                .andExpect(status().isCreated());
        postJson("/api/v1/projects", "{\"code\":\"%s\",\"name\":\"空项目\",\"status\":\"ACTIVE\"}".formatted(other))
                .andExpect(status().isCreated());
        postJson("/api/v1/sites", """
                {"code":"%s","name":"看板站点","projectCode":"%s","timezone":"Asia/Shanghai","status":"ACTIVE"}
                """.formatted(site, project)).andExpect(status().isCreated());
        long tenantId = defaultTenantId();
        String insert = "insert into dashboard (tenant_id, scope_project_id, scope_site_id, name, layout, created_by_name, "
                + "updated_by_name) values (?, ?, ?, ?, '{}'::jsonb, 'seed', 'seed') returning id";
        long otherId = jdbc.queryForObject("select id from project where tenant_id = ? and code = ?", Long.class, tenantId, other);
        long siteId = jdbc.queryForObject("select id from site where tenant_id = ? and code = ?", Long.class, tenantId, site);
        long onProject1 = jdbc.queryForObject(insert, Long.class, tenantId, otherId, null, unique("引用一"));
        long onProject2 = jdbc.queryForObject(insert, Long.class, tenantId, otherId, null, unique("引用二"));
        long onSite = jdbc.queryForObject(insert, Long.class, tenantId, null, siteId, unique("引用三"));

        mvc.perform(delete("/api/v1/projects/{code}", other).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCOPE_IN_USE"))
                .andExpect(jsonPath("$.detail").value("有 2 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除"));
        mvc.perform(delete("/api/v1/sites/{code}", site).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCOPE_IN_USE"))
                .andExpect(jsonPath("$.detail").value("有 1 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除"));

        jdbc.update("delete from dashboard where id in (?, ?, ?)", onProject1, onProject2, onSite);
        mvc.perform(delete("/api/v1/sites/{code}", site).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());
        mvc.perform(delete("/api/v1/projects/{code}", other).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());
    }

    /** V0.6-C：被报表计划引用为范围的项目 / 站点同样不能删除（引用数与仪表盘合计），解除引用后可删。 */
    @Test
    void deleteSiteReferencedByReport409() throws Exception {
        String project = unique("p");
        String site = unique("s");
        postJson("/api/v1/projects", "{\"code\":\"%s\",\"name\":\"报表项目\",\"status\":\"ACTIVE\"}".formatted(project))
                .andExpect(status().isCreated());
        postJson("/api/v1/sites", """
                {"code":"%s","name":"报表站点","projectCode":"%s","timezone":"Asia/Shanghai","status":"ACTIVE"}
                """.formatted(site, project)).andExpect(status().isCreated());
        long tenantId = defaultTenantId();
        long projectId = jdbc.queryForObject("select id from project where tenant_id = ? and code = ?", Long.class, tenantId, project);
        long siteId = jdbc.queryForObject("select id from site where tenant_id = ? and code = ?", Long.class, tenantId, site);
        String schedule = """
                insert into report_schedule (tenant_id, scope_project_id, scope_site_id, name, type, params, frequency,
                    send_time, timezone, enabled, created_by_name, updated_by_name)
                values (?, ?, ?, ?, 'DEVICE_STATUS', '{}', 'DAILY', '08:00', 'Asia/Shanghai', false, 'seed', 'seed')
                returning id
                """;
        long onSite = jdbc.queryForObject(schedule, Long.class, tenantId, null, siteId, unique("站点日报"));
        long dashboard = jdbc.queryForObject("insert into dashboard (tenant_id, scope_project_id, scope_site_id, name, layout, "
                + "created_by_name, updated_by_name) values (?, null, ?, ?, '{}'::jsonb, 'seed', 'seed') returning id",
                Long.class, tenantId, siteId, unique("站点看板"));

        mvc.perform(delete("/api/v1/sites/{code}", site).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCOPE_IN_USE"))
                .andExpect(jsonPath("$.detail").value("有 2 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除"));
        jdbc.update("delete from dashboard where id = ?", dashboard);
        mvc.perform(delete("/api/v1/sites/{code}", site).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("有 1 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除"));
        jdbc.update("delete from report_schedule where id = ?", onSite);
        mvc.perform(delete("/api/v1/sites/{code}", site).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());

        long onProject = jdbc.queryForObject(schedule, Long.class, tenantId, projectId, null, unique("项目日报"));
        mvc.perform(delete("/api/v1/projects/{code}", project).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCOPE_IN_USE"))
                .andExpect(jsonPath("$.detail").value("有 1 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除"));
        jdbc.update("delete from report_schedule where id = ?", onProject);
        mvc.perform(delete("/api/v1/projects/{code}", project).header(HttpHeaders.AUTHORIZATION, auth))
                .andExpect(status().isNoContent());
    }

    private org.springframework.test.web.servlet.ResultActions postJson(String path, String json) throws Exception {
        return mvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private org.springframework.test.web.servlet.ResultActions putJson(String path, String json) throws Exception {
        return mvc.perform(put(path).header(HttpHeaders.AUTHORIZATION, auth)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }
}
