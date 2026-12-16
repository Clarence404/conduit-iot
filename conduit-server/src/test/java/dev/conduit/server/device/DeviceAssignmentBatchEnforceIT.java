package dev.conduit.server.device;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的批量调整归属（V0.6-A spec 2.4、3.4）：源设备与目标站点都在 device.manage 上下文中查询；
 * 源设备在范围外记 DEVICE_NOT_FOUND（与不存在不区分），目标站点无 device.manage 404 SITE_NOT_FOUND，
 * 没有 device.manage 的身份在网关得 403（集合 / 动作入口，不是资源 404）。
 * <p>每个测试用独立租户：项目 PA（站点 A1 含资产 X、站点 A2）。设备 a1（A1）、a2（A2）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class DeviceAssignmentBatchEnforceIT extends IntegrationTestBase {

    private static final String PATH = "/api/v1/devices/assignment/batch";

    private long tenant;
    private String admin;
    private String productKey;
    private String pa;
    private String a1;
    private long a1Id;
    private String a2;
    private long a2Id;
    private String assetX;
    private long assetXId;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("dae-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        // 首次访问使旧租户管理员被接管为兼容 OWNER（与其他 enforce 测试相同）
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '批量归属授权产品')", tenant, productKey);
        pa = unique("p");
        long paId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目甲') returning id",
                Long.class, tenant, pa);
        a1 = unique("s");
        a2 = unique("s");
        a1Id = site(paId, a1, "甲一站");
        a2Id = site(paId, a2, "甲二站");
        assetX = unique("a");
        assetXId = jdbc.queryForObject("insert into asset (tenant_id, site_id, code, name) values (?, ?, ?, '甲一站设备区') returning id",
                Long.class, tenant, a1Id, assetX);
        device(a1Id, "a1");
        device(a2Id, "a2");
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from asset where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long site(long project, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, code, name);
    }

    private void device(long site, String label) {
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product where product_key = ?",
                tenant, site, key(label), "设备 " + label, productKey);
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    /** 新建租户成员并整体替换其绑定，返回令牌。 */
    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private String siteOperator(String site) throws Exception {
        return member("[{\"roleKey\":\"OPERATOR\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(pa, site));
    }

    private ResultActions assign(String token, List<String> keys, String siteCode, String assetCode) throws Exception {
        String list = String.join(",", keys.stream().map(k -> "\"" + k + "\"").toList());
        String body = "{\"deviceKeys\":[%s],\"siteCode\":\"%s\",\"assetCode\":%s}"
                .formatted(list, siteCode, assetCode == null ? "null" : "\"" + assetCode + "\"");
        return mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private Map<String, Object> placement(String label) {
        return jdbc.queryForMap("select site_id, asset_id from device where device_key = ?", key(label));
    }

    @Test
    void sourceOutsideScopeIsDeviceNotFound() throws Exception {
        String operator = siteOperator(a1);
        // 范围内：挂到本站点的资产
        assign(operator, List.of(key("a1")), a1, assetX).andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(1));
        assertThat(placement("a1")).containsEntry("asset_id", assetXId);
        // 甲二站的设备：与不存在同样 DEVICE_NOT_FOUND，整体回滚
        String body = assign(operator, List.of(key("a1"), key("a2")), a1, null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ASSIGNMENT_INVALID"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<Map<String, Object>> errors = JsonPath.read(body, "$.errors");
        assertThat(errors).containsExactly(Map.of("deviceKey", key("a2"), "code", "DEVICE_NOT_FOUND"));
        assertThat(placement("a1")).containsEntry("asset_id", assetXId);
        assertThat(placement("a2")).containsEntry("site_id", a2Id);
    }

    @Test
    void targetSiteWithoutManageIs404() throws Exception {
        // 甲一站运维 + 甲二站只读：甲二站可见但没有 device.manage
        String user = member("""
                [{"roleKey":"OPERATOR","scopeType":"SITE","projectCode":"%s","siteCode":"%s"},
                 {"roleKey":"VIEWER","scopeType":"SITE","projectCode":"%s","siteCode":"%s"}]
                """.formatted(pa, a1, pa, a2));
        assign(user, List.of(key("a1")), a2, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SITE_NOT_FOUND"));
        assertThat(placement("a1")).containsEntry("site_id", a1Id);
        // 租户所有者可以
        assign(admin, List.of(key("a1")), a2, null).andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(1));
        assertThat(placement("a1")).containsEntry("site_id", a2Id);
    }

    @Test
    void viewerGets403NotResource404() throws Exception {
        String viewer = member("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"TENANT\"}]");
        assign(viewer, List.of(key("a1")), a2, null).andExpect(status().isForbidden());
        assertThat(placement("a1")).containsEntry("site_id", a1Id);
    }
}
