package dev.conduit.server.dashboard;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * read-only 授权模式下的仪表盘（V0.6-A spec 5.5）：照常可看，任何写操作被拒，视图权限只剩 dashboard.read。
 * 授权模式是启动参数，因此与 enforce 用例分成两个类（各自一个应用上下文）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=read-only")
class DashboardApiReadOnlyIT extends IntegrationTestBase {

    @Test
    void readOnlyModeBlocksWrite() throws Exception {
        long tenant = createTenant("dbr-");
        String admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        long id = jdbc.queryForObject("""
                insert into dashboard (tenant_id, name, layout, created_by_name, updated_by_name)
                values (?, '只读模式看板', '{"schema":1,"widgets":[]}'::jsonb, 'seed', 'seed') returning id
                """, Long.class, tenant);
        mvc.perform(get("/api/v1/dashboards").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/v1/dashboards/{id}", id).header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions", containsInAnyOrder("dashboard.read")));
        mvc.perform(post("/api/v1/dashboards").header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"不得写入\"}")).andExpect(status().isForbidden());
        mvc.perform(put("/api/v1/dashboards/{id}", id).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改名\",\"layout\":{\"widgets\":[]},\"expectedVersion\":1}")).andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/dashboards/{id}/copy", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/dashboards/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("select name from dashboard where id = ?", String.class, id)).isEqualTo("只读模式看板");
    }
}
