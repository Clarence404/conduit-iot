package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的 API 密钥（V0.7-A spec 5.2）：密钥权限 = 用户当前权限 ∩ 访问级别 ∩ 开放清单。只绑某站点的运维人员的
 * FULL 密钥只见该站点设备、他站点设备详情 404；撤销绑定后下一请求即失权；持有 apikey.manage 的管理员的密钥也管不了密钥。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class ApiKeyAuthEnforceIT extends IntegrationTestBase {

    @Autowired
    ObjectMapper json;

    private long tenant;
    private String admin;
    private String project;
    private String siteA;
    private String productKey;
    private final List<String> deviceKeys = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("akx-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        // 首次访问使旧租户管理员被接管为兼容 OWNER（与其他 enforce 测试相同）
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '密钥范围产品')", tenant, productKey);
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目甲') returning id",
                Long.class, tenant, project);
        siteA = unique("s");
        long a = site(projectId, siteA, "甲一站");
        long b = site(projectId, unique("s"), "甲二站");
        device(a, "a");
        device(b, "b");
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long site(long projectId, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, name);
    }

    private void device(long site, String label) {
        String key = "t" + tenant + "-" + label;
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                        + "select ?, id, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED' from product where product_key = ?",
                tenant, site, key, "设备 " + label, productKey);
        deviceKeys.add(key);
    }

    private String createKey(String jwt) throws Exception {
        String body = mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, jwt)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"%s\",\"access\":\"FULL\"}".formatted(unique("k"))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return "Bearer " + json.readTree(body).path("token").asText();
    }

    private void bind(String username, String bindingsJson) throws Exception {
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
    }

    private List<String> listedKeys(String key) throws Exception {
        String body = mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, key))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        List<String> keys = new ArrayList<>();
        for (JsonNode item : json.readTree(body).path("items")) {
            keys.add(item.path("deviceKey").asText());
        }
        return keys;
    }

    @Test
    void siteOperatorKeySeesOnlyItsSiteAndLosesAccessOnUnbind() throws Exception {
        String operator = createUser(tenant, Roles.TENANT_VIEWER, false);
        String key = createKey(bearer(login(operator, TEST_PASSWORD)));
        bind(operator, "[{\"roleKey\":\"OPERATOR\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(project, siteA));

        assertThat(listedKeys(key)).containsExactly(deviceKeys.get(0));
        mvc.perform(get("/api/v1/devices/{k}", deviceKeys.get(0)).header(HttpHeaders.AUTHORIZATION, key))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/devices/{k}", deviceKeys.get(1)).header(HttpHeaders.AUTHORIZATION, key))
                .andExpect(status().isNotFound());

        bind(operator, "[]");
        int status = mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, key))
                .andReturn().getResponse().getStatus();
        if (status == 200) {
            assertThat(listedKeys(key)).isEmpty();
        } else {
            assertThat(status).isEqualTo(403);
        }
        mvc.perform(get("/api/v1/devices/{k}", deviceKeys.get(0)).header(HttpHeaders.AUTHORIZATION, key))
                .andExpect(status().isNotFound());
    }

    @Test
    void apikeyManageHolderKeyStillCannotManageKeys() throws Exception {
        String key = createKey(admin);
        mvc.perform(get("/api/v1/api-keys").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/api-keys").header(HttpHeaders.AUTHORIZATION, key))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("API_KEY_PATH_NOT_ALLOWED"));
        mvc.perform(get("/api/v1/devices").header(HttpHeaders.AUTHORIZATION, key)).andExpect(status().isOk());
    }
}
