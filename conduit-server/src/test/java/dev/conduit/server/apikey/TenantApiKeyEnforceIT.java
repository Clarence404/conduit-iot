package dev.conduit.server.apikey;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的本租户密钥管理（V0.7-A spec 9.2）：apikey.manage 只属于 TENANT_OWNER / TENANT_ADMIN，且必须租户级持有；
 * 项目管理员集合入口 403、单个密钥 404；自定义角色只有租户级绑定才可用，项目级绑定同一角色 403。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class TenantApiKeyEnforceIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String project;
    private long keyId;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("ake-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        project = unique("p");
        jdbc.update("insert into project (tenant_id, code, name) values (?, ?, '项目甲')", tenant, project);
        String body = mvc.perform(post("/api/v1/me/api-keys").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"管理员的\",\"access\":\"FULL\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        keyId = ((Number) JsonPath.read(body, "$.key.id")).longValue();
    }

    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private String tenantRole(String role) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"TENANT\"}]".formatted(role));
    }

    private String projectRole(String role) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(role, project));
    }

    private void customRole(String key, String scopeMask, String permissions) throws Exception {
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"%s\",\"name\":\"密钥自定义 %s\",\"scopeMask\":\"%s\",\"permissions\":%s}"
                        .formatted(key, key, scopeMask, permissions))).andExpect(status().is2xxSuccessful());
    }

    private int listStatus(String token) throws Exception {
        return mvc.perform(get("/api/v1/api-keys").header(HttpHeaders.AUTHORIZATION, token)).andReturn().getResponse().getStatus();
    }

    private int revokeStatus(String token) throws Exception {
        return mvc.perform(post("/api/v1/api-keys/{id}/revoke", keyId).header(HttpHeaders.AUTHORIZATION, token))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void ownerAndTenantAdminCanList() throws Exception {
        mvc.perform(get("/api/v1/api-keys").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
        assertThat(listStatus(tenantRole("TENANT_OWNER"))).isEqualTo(200);
        assertThat(listStatus(tenantRole("TENANT_ADMIN"))).isEqualTo(200);
        assertThat(listStatus(tenantRole("VIEWER"))).isEqualTo(403);
    }

    @Test
    void projectAdminCollection403Single404() throws Exception {
        String pa = projectRole("PROJECT_ADMIN");
        assertThat(listStatus(pa)).isEqualTo(403);
        assertThat(revokeStatus(pa)).isEqualTo(404);
        assertThat(jdbc.queryForObject("select status from api_key where id = ?", String.class, keyId)).isEqualTo("ACTIVE");
    }

    @Test
    void customRoleOnlyAtTenantLevel() throws Exception {
        String key = "CUSTOM_AK_" + unique("r").toUpperCase();
        customRole(key, "TENANT,PROJECT,SITE", "[\"apikey.manage\"]");
        String projectLevel = projectRole(key);
        assertThat(listStatus(projectLevel)).isEqualTo(403);
        assertThat(revokeStatus(projectLevel)).isEqualTo(404);
        String tenantLevel = tenantRole(key);
        assertThat(listStatus(tenantLevel)).isEqualTo(200);
        assertThat(revokeStatus(tenantLevel)).isEqualTo(200);
    }
}
