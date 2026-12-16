package dev.conduit.server.telemetry;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的多设备最新值（V0.6-A spec 2.4、4.1）：设备按 telemetry.latest.read 的范围查询，范围外的设备与不存在的
 * 同样进 missing；POST 按读请求处理，read-only 授权模式照常放行。
 * <p>每个测试用独立租户：项目 PA（站点 A1、A2），设备 a1（A1）、a2（A2）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class LatestBatchEnforceIT extends IntegrationTestBase {

    @Autowired
    LatestValueStore latest;

    @Autowired
    AuthorizationService authorization;

    private long tenant;
    private String admin;
    private String productKey;
    private String pa;
    private String a1;
    private final List<String> deviceKeys = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("lbe-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        // 首次访问使旧租户管理员被接管为兼容 OWNER（与其他 enforce 测试相同）
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '范围最新值产品')", tenant, productKey);
        insertProperty(productKey, "pac", "交流功率", "DOUBLE", "kW", null, null, 2, null);
        pa = unique("p");
        long paId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目甲') returning id",
                Long.class, tenant, pa);
        a1 = unique("s");
        long a1Id = site(paId, a1, "甲一站");
        long a2Id = site(paId, unique("s"), "甲二站");
        device(a1Id, "a1");
        device(a2Id, "a2");
        latest.update(key("a1"), 1000, Map.of("pac", 10.0));
        latest.update(key("a2"), 1000, Map.of("pac", 20.0));
    }

    @AfterEach
    void cleanUp() {
        deviceKeys.forEach(dk -> redis.delete(LatestValueStore.key(dk)));
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from product_property where tenant_id = ?", tenant);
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
        deviceKeys.add(key(label));
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private String siteViewer() throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"VIEWER\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                        .formatted(pa, a1))).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private ResultActions batch(String token, String... deviceKeys) throws Exception {
        StringBuilder body = new StringBuilder("{\"items\":[");
        for (int i = 0; i < deviceKeys.length; i++) {
            body.append(i == 0 ? "" : ",").append("{\"deviceKey\":\"").append(deviceKeys[i])
                    .append("\",\"properties\":[\"pac\"]}");
        }
        return mvc.perform(post("/api/v1/telemetry/latest/batch").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body.append("]}").toString()));
    }

    @Test
    void outOfScopeDeviceInMissing() throws Exception {
        String viewer = siteViewer();
        batch(viewer, key("a1"), key("a2"), "no-such-device").andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].deviceKey").value(key("a1")))
                .andExpect(jsonPath("$.items[0].values[0].value").value(10.0))
                .andExpect(jsonPath("$.missing", contains(key("a2"), "no-such-device")));
        // 租户所有者两台都看得到
        batch(admin, key("a1"), key("a2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2)).andExpect(jsonPath("$.missing.length()").value(0));
    }

    @Test
    void readOnlyModeAllowed() throws Exception {
        String viewer = siteViewer();
        // 切到 read-only 授权模式（同一上下文，结束后恢复）：POST 照常放行、范围不变，其他写请求仍被拒
        String mode = authorization.mode();
        ReflectionTestUtils.setField(authorization, "mode", "read-only");
        try {
            batch(admin, key("a1"), key("a2")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(2));
            batch(viewer, key("a1"), key("a2")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.missing", contains(key("a2"))));
            mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, admin)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"只读模式不得写入\"}"))
                    .andExpect(status().isForbidden());
        } finally {
            ReflectionTestUtils.setField(authorization, "mode", mode);
        }
    }
}
