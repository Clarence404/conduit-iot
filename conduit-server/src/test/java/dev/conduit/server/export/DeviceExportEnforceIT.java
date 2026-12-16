package dev.conduit.server.export;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的导出范围（V0.6-B spec 4.1）：站点级用户只导出本站点的设备与告警，看不到的站点编码 400；
 * 没有 device.read / alarm.read 的成员 403。
 * <p>每个测试用独立租户：项目 P（站点 S1、S2），设备 a（S1）、b（S2），各有一条活跃告警。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class DeviceExportEnforceIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String project;
    private String s1;
    private String s2;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dee-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        String productKey = unique("pk");
        long productId = jdbc.queryForObject("insert into product (tenant_id, product_key, name) values (?, ?, '范围导出产品') "
                + "returning id", Long.class, tenant, productKey);
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '导出项目') returning id",
                Long.class, tenant, project);
        s1 = unique("s");
        s2 = unique("s");
        long s1Id = site(projectId, s1, "一号站");
        long s2Id = site(projectId, s2, "二号站");
        long ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', '{"offlineMinutes":1}'::jsonb) returning id
                """, Long.class, tenant, productId);
        for (String[] d : List.of(new String[]{"a", String.valueOf(s1Id)}, new String[]{"b", String.valueOf(s2Id)})) {
            long deviceId = jdbc.queryForObject("insert into device (tenant_id, product_id, site_id, device_key, name, "
                            + "secret_hash, secret_salt, status) values (?, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), "
                            + "'ENABLED') returning id",
                    Long.class, tenant, productId, Long.parseLong(d[1]), key(d[0]), "设备 " + d[0]);
            jdbc.update("""
                    insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                    values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, 'ACTIVE', now())
                    """, tenant, ruleId, productId, deviceId);
        }
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from alarm where tenant_id = ?", tenant);
        jdbc.update("delete from alarm_rule where tenant_id = ?", tenant);
        jdbc.update("update device set gateway_device_id = null where tenant_id = ?", tenant);
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long site(long projectId, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, name);
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private MockHttpServletResponse export(String token, String path) throws Exception {
        return mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, token)).andReturn().getResponse();
    }

    private static List<String> lines(MockHttpServletResponse r) {
        assertThat(r.getStatus()).isEqualTo(200);
        byte[] body = r.getContentAsByteArray();
        return List.of(new String(body, 3, body.length - 3, StandardCharsets.UTF_8).split("\r\n"));
    }

    @Test
    void siteUserExportsOnlyOwnSite() throws Exception {
        String viewer = member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(project, s1));
        List<String> devices = lines(export(viewer, "/api/v1/device-exports"));
        assertThat(devices.subList(1, devices.size())).hasSize(1).allMatch(l -> l.startsWith(key("a") + ","));
        List<String> alarms = lines(export(viewer, "/api/v1/alarms/export"));
        assertThat(alarms.subList(1, alarms.size())).hasSize(1).allMatch(l -> l.contains("," + key("a") + ","));
        // 关联对象按调用者范围：a 经 S2 的 b 接入时，S1 用户看到「经网关」但不得到网关 Key（与设备视图一致）
        jdbc.update("update device set gateway_device_id = (select id from device where device_key = ?) where device_key = ?",
                key("b"), key("a"));
        String[] a = lines(export(viewer, "/api/v1/device-exports")).get(1).split(",", -1);
        assertThat(a[6]).isEqualTo("经网关");
        assertThat(a[7]).isEmpty();
        assertThat(a[8]).isEqualTo("导出项目");
        assertThat(a[9]).isEqualTo("一号站");
        assertThat(lines(export(admin, "/api/v1/device-exports?keyword=" + key("a"))).get(1).split(",", -1)[7])
                .isEqualTo(key("b"));
        // 看不到的站点编码与不存在同样 400
        assertThat(export(viewer, "/api/v1/device-exports?siteCode=" + s2).getStatus()).isEqualTo(400);
        assertThat(export(viewer, "/api/v1/alarms/export?siteCode=" + s2).getStatus()).isEqualTo(400);
        // 管理员两台都在
        assertThat(lines(export(admin, "/api/v1/device-exports"))).hasSize(3);
        assertThat(lines(export(admin, "/api/v1/alarms/export"))).hasSize(3);
    }

    @Test
    void memberWithoutReadPermissionIsForbidden() throws Exception {
        // 没有任何绑定的已接管成员：既无 device.read 也无 alarm.read，集合入口 403
        String nobody = member("[]");
        assertThat(export(nobody, "/api/v1/device-exports").getStatus()).isEqualTo(403);
        assertThat(export(nobody, "/api/v1/alarms/export").getStatus()).isEqualTo(403);
    }
}
