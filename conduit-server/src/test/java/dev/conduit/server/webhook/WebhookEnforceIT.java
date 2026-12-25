package dev.conduit.server.webhook;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** enforce 授权模式下的数据推送：只有租户级持有 push.manage 的 TENANT_OWNER / TENANT_ADMIN 可用，运维与项目管理员 403。 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class WebhookEnforceIT extends IntegrationTestBase {

    @Test
    void onlyTenantAdmins() throws Exception {
        long tenant = createTenant("whe-");
        String admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        String project = unique("p");
        jdbc.update("insert into project (tenant_id, code, name) values (?, ?, '项目甲')", tenant, project);
        assertThat(list(tenant, admin, "TENANT_OWNER", null)).isEqualTo(200);
        assertThat(list(tenant, admin, "TENANT_ADMIN", null)).isEqualTo(200);
        assertThat(list(tenant, admin, "VIEWER", null)).isEqualTo(403);
        assertThat(list(tenant, admin, "PROJECT_ADMIN", project)).isEqualTo(403);
        assertThat(list(tenant, admin, "OPERATOR", project)).isEqualTo(403);
    }

    private int list(long tenant, String admin, String role, String project) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        String binding = project == null ? "[{\"roleKey\":\"%s\",\"scopeType\":\"TENANT\"}]".formatted(role)
                : "[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(role, project);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(binding)).andExpect(status().isOk());
        int events = httpStatus("/api/v1/webhooks", username);
        assertThat(httpStatus("/api/v1/data-forwards", username)).as("数据转发与事件推送同权限").isEqualTo(events);
        return events;
    }

    private int httpStatus(String path, String username) throws Exception {
        return mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer(login(username, TEST_PASSWORD))))
                .andReturn().getResponse().getStatus();
    }
}
