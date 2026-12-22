package dev.conduit.server.report;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * read-only 授权模式下的报表计划（V0.6-C spec 8）：照常可看，任何写操作与收件人候选（按写请求处理）都被拒（403），
 * 视图的 {@code permissions.manage} 为 false。
 * <p>需要单独的 Spring 上下文（授权模式在启动时确定），因此与 {@code ReportScheduleEnforceIT} 分开。
 */
@SpringBootTest(properties = "conduit.authorization.mode=read-only")
class ReportScheduleReadOnlyIT extends IntegrationTestBase {

    @Test
    void readOnlyModeRejectsWrites() throws Exception {
        long tenant = createTenant("rpr-");
        String admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        long id = jdbc.queryForObject("""
                insert into report_schedule (tenant_id, name, type, params, frequency, send_time, timezone, enabled,
                    owner_user_id, created_by_name, updated_by_name)
                values (?, '只读模式日报', 'DEVICE_STATUS', '{}', 'DAILY', '08:00', 'Asia/Shanghai', false, ?, 'seed', 'seed')
                returning id
                """, Long.class, tenant, jdbc.queryForObject("select id from app_user where tenant_id = ?", Long.class, tenant));
        mvc.perform(get("/api/v1/report-schedules").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].permissions.manage").value(false))
                .andExpect(jsonPath("$.items[0].permissions.download").value(true));
        mvc.perform(get("/api/v1/report-schedules/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/report-schedules/{id}/runs", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/report-schedules").header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"新\",\"type\":\"DEVICE_STATUS\",\"scope\":{\"type\":\"TENANT\"},"
                        + "\"frequency\":\"DAILY\",\"sendTime\":\"08:00\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/report-schedules/recipients?type=DEVICE_STATUS").header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isForbidden());
        // 单个计划的写操作在只读模式下按资源路径处理：404（与仪表盘、批量任务一致）
        mvc.perform(post("/api/v1/report-schedules/{id}/run", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
    }
}
