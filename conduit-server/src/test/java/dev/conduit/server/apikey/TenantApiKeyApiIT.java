package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 本租户全部密钥 /api/v1/api-keys（shadow 授权模式，V0.7-A spec 9.2）：租户管理员列出全部密钥（带所属用户）、
 * 关键字 / 状态 / 用户名筛选、吊销他人密钥；只读用户 GET 与 POST 都 403；没有创建入口；他租户密钥 404。
 */
class TenantApiKeyApiIT extends IntegrationTestBase {

    @Autowired
    ObjectMapper json;

    private long tenant;
    private String adminName;
    private String admin;
    private String aliceName;
    private String alice;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("akt-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        aliceName = createUser(tenant, Roles.TENANT_VIEWER, false);
        jdbc.update("update app_user set display_name = '爱丽丝' where username = ?", aliceName);
        alice = bearer(login(aliceName, TEST_PASSWORD));
    }

    private JsonNode tree(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode createMine(String token, String name) throws Exception {
        return tree(mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"%s\",\"access\":\"FULL\"}".formatted(name)))
                .andExpect(status().isCreated())).path("key");
    }

    /** 列出本租户密钥；params 为「名, 值」交替。 */
    private ResultActions listAll(String token, String... params) throws Exception {
        var req = get("/api/v1/api-keys").header(HttpHeaders.AUTHORIZATION, token);
        for (int i = 0; i + 1 < params.length; i += 2) {
            req.param(params[i], params[i + 1]);
        }
        return mvc.perform(req);
    }

    @Test
    void adminListsAllWithUser() throws Exception {
        createMine(admin, "管理员的");
        createMine(alice, "爱丽丝的");
        JsonNode page = tree(listAll(admin).andExpect(status().isOk()));
        assertThat(page.path("total").asLong()).isEqualTo(2);
        Map<String, JsonNode> byName = new HashMap<>();
        page.path("items").forEach(k -> byName.put(k.path("name").asText(), k));
        assertThat(byName.get("爱丽丝的").path("user").path("username").asText()).isEqualTo(aliceName);
        assertThat(byName.get("爱丽丝的").path("user").path("displayName").asText()).isEqualTo("爱丽丝");
        assertThat(byName.get("管理员的").path("user").path("username").asText()).isEqualTo(adminName);
        assertThat(page.toString()).doesNotContain("secretHash").doesNotContain("\"token\"");
    }

    @Test
    void filters() throws Exception {
        createMine(admin, "生产环境");
        JsonNode pct = createMine(alice, "a%b");
        JsonNode revoked = createMine(alice, "旧脚本");
        mvc.perform(post("/api/v1/api-keys/{id}/revoke", revoked.path("id").asLong())
                .header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());

        assertThat(tree(listAll(admin, "keyword", "生产")).path("total").asLong()).isEqualTo(1);
        // % 按字面
        JsonNode byPct = tree(listAll(admin, "keyword", "%"));
        assertThat(byPct.path("total").asLong()).isEqualTo(1);
        assertThat(byPct.path("items").get(0).path("name").asText()).isEqualTo("a%b");
        // keyId 匹配
        String keyId = pct.path("keyId").asText();
        JsonNode byKeyId = tree(listAll(admin, "keyword", keyId.substring(2, 10)));
        assertThat(byKeyId.path("items").get(0).path("keyId").asText()).isEqualTo(keyId);

        JsonNode rev = tree(listAll(admin, "status", "REVOKED"));
        assertThat(rev.path("total").asLong()).isEqualTo(1);
        assertThat(rev.path("items").get(0).path("name").asText()).isEqualTo("旧脚本");
        assertThat(tree(listAll(admin, "status", "ACTIVE")).path("total").asLong()).isEqualTo(2);

        assertThat(tree(listAll(admin, "username", aliceName)).path("total").asLong()).isEqualTo(2);
        JsonNode none = tree(listAll(admin, "username", "nobody-here").andExpect(status().isOk()));
        assertThat(none.path("total").asLong()).isZero();
        assertThat(none.path("items").size()).isZero();

        listAll(admin, "status", "FOO").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("status"));
    }

    @Test
    void adminRevokesOthers() throws Exception {
        long id = createMine(alice, "被管理员吊销").path("id").asLong();
        JsonNode v = tree(mvc.perform(post("/api/v1/api-keys/{id}/revoke", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()));
        assertThat(v.path("status").asText()).isEqualTo("REVOKED");
        assertThat(v.path("revokedByName").asText()).isEqualTo(adminName);
        mvc.perform(post("/api/v1/api-keys/{id}/revoke", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("API_KEY_REVOKED"));
    }

    @Test
    void viewerForbidden() throws Exception {
        long id = createMine(admin, "管理员的").path("id").asLong();
        listAll(alice).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/api-keys/{id}/revoke", id).header(HttpHeaders.AUTHORIZATION, alice))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("select status from api_key where id = ?", String.class, id)).isEqualTo("ACTIVE");
    }

    @Test
    void noCreateEndpoint() throws Exception {
        int status = mvc.perform(post("/api/v1/api-keys").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\",\"access\":\"FULL\"}"))
                .andReturn().getResponse().getStatus();
        assertThat(status).isIn(403, 405);
        assertThat(jdbc.queryForObject("select count(*) from api_key where tenant_id = ?", Integer.class, tenant)).isZero();
    }

    @Test
    void otherTenantKey404() throws Exception {
        long other = createTenant("akt2-");
        String otherUser = bearer(login(createUser(other, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        long id = createMine(otherUser, "别家的").path("id").asLong();
        mvc.perform(post("/api/v1/api-keys/{id}/revoke", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
        assertThat(tree(listAll(admin)).path("total").asLong()).isZero();
        assertThat(jdbc.queryForObject("select status from api_key where id = ?", String.class, id)).isEqualTo("ACTIVE");
    }
}
