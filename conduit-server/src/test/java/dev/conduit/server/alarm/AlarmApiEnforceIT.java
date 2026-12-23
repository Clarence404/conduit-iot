package dev.conduit.server.alarm;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的告警（spec 8）：列表在 SQL 中按调用者 alarm.read 的设备范围过滤，详情与确认先查设备范围、范围外 404 / 跳过，
 * 确认要 alarm.ack（只读角色 403），规则列表的活跃告警数只数范围内设备的活跃告警。
 * <p>租户内：项目 PA（站点 A1、A2）、项目 PB（站点 B1）各一台设备，每台一条已恢复未确认的告警与一条活跃告警（同一规则）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class AlarmApiEnforceIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String pa;
    private String a1;
    private String a2;
    private final long[] unacked = new long[3];
    private long ruleId;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("ale-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        pa = unique("p");
        String pb = unique("p");
        long paId = project(pa);
        long pbId = project(pb);
        a1 = unique("s");
        a2 = unique("s");
        long a1Id = site(paId, a1);
        long a2Id = site(paId, a2);
        long b1Id = site(pbId, unique("s"));
        long[] sites = {a1Id, a2Id, b1Id};
        for (int i = 0; i < 3; i++) {
            TestDevice d = createDevice(tenant, "ENABLED");
            jdbc.update("update device set site_id = ? where device_key = ?", sites[i], d.deviceKey());
            long deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
            long productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, d.productKey());
            if (i == 0) {
                ruleId = jdbc.queryForObject("""
                        insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                        values (?, ?, '离线', 'OFFLINE', 'MAJOR', '{"offlineMinutes":5}'::jsonb) returning id
                        """, Long.class, tenant, productId);
            }
            unacked[i] = alarm(productId, deviceId, "RECOVERED");
            alarm(productId, deviceId, "ACTIVE");
        }
    }

    private long alarm(long productId, long deviceId, String status) {
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, recovered_at)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, ?, now() - interval '1 hour', %s) returning id
                """.formatted("RECOVERED".equals(status) ? "now()" : "null"),
                Long.class, tenant, ruleId, productId, deviceId, status);
    }

    private long project(String code) {
        return jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, code, "项目 " + code);
    }

    private long site(long project, String code) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, project, code, "站点 " + code);
    }

    private String member(String bindingsJson) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
        return bearer(login(username, TEST_PASSWORD));
    }

    private String siteRole(String role, String site) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(role, pa, site));
    }

    private ResultActions list(String token, String query) throws Exception {
        return mvc.perform(get("/api/v1/alarms" + query).header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions ack(String token, String body) throws Exception {
        return mvc.perform(post("/api/v1/alarms/ack").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static int i(long v) {
        return (int) v;
    }

    @Test
    void ackOutOfScopeIsSkipped() throws Exception {
        String operator = siteRole("OPERATOR", a1);
        list(operator, "?state=ALL").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].canAck").value(true));
        mvc.perform(get("/api/v1/alarms/{id}", unacked[1]).header(HttpHeaders.AUTHORIZATION, operator))
                .andExpect(status().isNotFound());
        ack(operator, "{\"ids\":[%d,%d,%d]}".formatted(unacked[0], unacked[1], unacked[2])).andExpect(status().isOk())
                .andExpect(jsonPath("$.acked", contains(i(unacked[0]))))
                .andExpect(jsonPath("$.skipped", containsInAnyOrder(i(unacked[1]), i(unacked[2]))));
        assertThat(jdbc.queryForObject("select count(*) from alarm where acked_at is not null and tenant_id = ?",
                Integer.class, tenant)).isEqualTo(1);
        // 租户管理员能确认全部范围
        ack(admin, "{\"ids\":[%d,%d]}".formatted(unacked[1], unacked[2])).andExpect(jsonPath("$.acked.length()").value(2));
    }

    @Test
    void viewerCannotAck() throws Exception {
        String viewer = siteRole("VIEWER", a1);
        // 集合入口：缺 alarm.ack 一律 403（范围内也不行）
        ack(viewer, "{\"ids\":[%d]}".formatted(unacked[0])).andExpect(status().isForbidden());
        list(viewer, "?state=ALL").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].canAck").value(false));
        mvc.perform(get("/api/v1/alarms/{id}", unacked[0]).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.alarm.canAck").value(false));
        assertThat(jdbc.queryForObject("select count(*) from alarm where acked_at is not null and tenant_id = ?",
                Integer.class, tenant)).isZero();
    }

    @Test
    void ruleListCountsOnlyActiveAlarmsInCallerScope() throws Exception {
        String viewer = siteRole("VIEWER", a1);
        mvc.perform(get("/api/v1/alarm-rules/{id}", ruleId).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.activeAlarmCount").value(1));
        mvc.perform(get("/api/v1/alarm-rules").header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(jsonPath("$.items[0].activeAlarmCount").value(1));
        mvc.perform(get("/api/v1/alarm-rules/{id}", ruleId).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.activeAlarmCount").value(3));
    }

    /** 范围外与不存在的告警：码与中英文 detail 完全一致，不暴露存在性（国际化 A）。 */
    @Test
    void outOfScopeAndMissingIdentical() throws Exception {
        String viewer = siteRole("VIEWER", a1);
        for (String lang : java.util.List.of("zh-CN", "en")) {
            String outOfScope = notFoundBody(viewer, unacked[1], lang);
            String missing = notFoundBody(viewer, 999999999, lang);
            assertThat((String) com.jayway.jsonpath.JsonPath.read(outOfScope, "$.code")).isEqualTo("ALARM_NOT_FOUND")
                    .isEqualTo(com.jayway.jsonpath.JsonPath.read(missing, "$.code"));
            assertThat((String) com.jayway.jsonpath.JsonPath.read(outOfScope, "$.detail"))
                    .isEqualTo(com.jayway.jsonpath.JsonPath.read(missing, "$.detail"));
        }
    }

    private String notFoundBody(String token, long alarmId, String lang) throws Exception {
        return mvc.perform(get("/api/v1/alarms/{id}", alarmId).header(HttpHeaders.AUTHORIZATION, token)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, lang))
                .andExpect(status().isNotFound()).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** V0.6-A 告警范围筛选（spec 4.3）按 alarm.read 解析组织对象：看不到的站点 400，看得到的只列授权设备的告警。 */
    @Test
    void scopeFilterLimitedToGrantedDevices() throws Exception {
        String viewer = siteRole("VIEWER", a1);
        list(viewer, "?state=ALL&siteCode=" + a2).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ORGANIZATION_NOT_FOUND"));
        list(viewer, "?state=ALL&siteCode=" + a1).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[*].id", org.hamcrest.Matchers.hasItem(i(unacked[0]))));
        // 项目筛选：同项目另一站点 A2 的告警不出现
        list(viewer, "?state=ALL&projectCode=" + pa).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2));
        // 租户所有者按项目看到 A1、A2 两台设备的 4 条
        list(admin, "?state=ALL&projectCode=" + pa).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(4));
        list(admin, "?state=ALL&siteCode=" + a2).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[*].id", org.hamcrest.Matchers.hasItem(i(unacked[1]))));
    }
}
