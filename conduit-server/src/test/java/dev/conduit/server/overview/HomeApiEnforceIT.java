package dev.conduit.server.overview;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.TelemetryPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 首页两个接口（enforce 授权模式）：站点一有一台离线设备（1 条紧急、2 条次要活跃告警），站点二有一台在线设备与一台从未上报的设备。
 * 租户管理员看到全部；只授权站点二的人只看到站点二的设备与告警，看不到全租户上报条数。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class HomeApiEnforceIT extends IntegrationTestBase {

    @Autowired
    PresenceStore presence;
    @Autowired
    UplinkStats uplink;
    @Autowired
    Snapshots snapshots;

    private long tenant;
    private String admin;
    private String project;
    private String s1;
    private String s2;
    private String offline;
    private String online;
    private String never;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("home-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目') returning id",
                Long.class, tenant, project);
        s1 = unique("s");
        s2 = unique("s");
        long id1 = site(projectId, s1);
        long id2 = site(projectId, s2);
        long now = System.currentTimeMillis();
        offline = device(id1);
        online = device(id2);
        never = device(id2);
        presence.apply(offline, false, now - 7_200_000, "");
        presence.apply(online, true, now, "");
        alarm(offline, "CRITICAL");
        alarm(offline, "MINOR");
        alarm(offline, "MINOR");
        uplink.record(List.of(new TelemetryPoint(tenant, "pk", offline, now, Map.of("t", 1.0)),
                new TelemetryPoint(tenant, "pk", online, now, Map.of("t", 1.0))));
        // 登录时已在后台预读，那时还没有这些设备
        snapshots.refresh();
    }

    private long site(long projectId, String code) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, "站点 " + code);
    }

    private String device(long siteId) {
        String key = createDevice(tenant, "ENABLED").deviceKey();
        jdbc.update("update device set site_id = ? where device_key = ?", siteId, key);
        return key;
    }

    /** 每条告警一条自己的规则：同一规则与设备只能有一条活跃告警。 */
    private void alarm(String deviceKey, String severity) {
        jdbc.update("""
                with d as (select id, product_id from device where device_key = ?),
                     r as (insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                           select ?, product_id, ?, 'OFFLINE', ?, '{"offlineMinutes":5}'::jsonb from d returning id, name)
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                select ?, r.id, r.name, 'OFFLINE', ?, d.product_id, d.id, 'ACTIVE', now() from d, r
                """, deviceKey, tenant, unique("r"), severity, tenant, severity);
    }

    private ResultActions call(String token, String path) throws Exception {
        return mvc.perform(get("/api/v1/overview/" + path).header(HttpHeaders.AUTHORIZATION, token)).andExpect(status().isOk());
    }

    @Test
    void adminSeesTheWholeTenant() throws Exception {
        call(admin, "status")
                .andExpect(jsonPath("$.alarms.critical").value(1))
                .andExpect(jsonPath("$.alarms.major").value(0))
                .andExpect(jsonPath("$.alarms.minor").value(2))
                .andExpect(jsonPath("$.alarms.mine").value(0))
                .andExpect(jsonPath("$.alarms.top[*].severity", contains("CRITICAL", "MINOR", "MINOR")))
                .andExpect(jsonPath("$.attention[*].deviceKey", contains(offline, never)))
                .andExpect(jsonPath("$.attention[*].reason", contains("OFFLINE", "NEVER_REPORTED")))
                // 有问题的站点在前
                .andExpect(jsonPath("$.sites[*].siteCode", contains(s1, s2)))
                .andExpect(jsonPath("$.sites[0].activeAlarms").value(3))
                .andExpect(jsonPath("$.sites[0].onlineCount").value(0))
                .andExpect(jsonPath("$.sites[1].deviceCount").value(2))
                .andExpect(jsonPath("$.sites[1].onlineCount").value(1));
        call(admin, "activity")
                .andExpect(jsonPath("$.uplink.hours", hasSize(24)))
                .andExpect(jsonPath("$.uplink.today").value(2))
                .andExpect(jsonPath("$.alarms", hasSize(7)))
                .andExpect(jsonPath("$.alarms[6].count").value(3));
    }

    @Test
    void siteMemberSeesOnlyThatSite() throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("[{\"roleKey\":\"OPERATOR\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                        .formatted(project, s2))).andExpect(status().isOk());
        String member = bearer(login(username, TEST_PASSWORD));

        call(member, "status")
                .andExpect(jsonPath("$.alarms.critical").value(0))
                .andExpect(jsonPath("$.alarms.minor").value(0))
                .andExpect(jsonPath("$.alarms.top", hasSize(0)))
                .andExpect(jsonPath("$.attention[*].deviceKey", contains(never)))
                .andExpect(jsonPath("$.sites[*].siteCode", contains(s2)));
        call(member, "activity")
                .andExpect(jsonPath("$.uplink").value(nullValue()))
                .andExpect(jsonPath("$.alarms[6].count").value(0));
    }

    @Test
    void requiresLogin() throws Exception {
        mvc.perform(get("/api/v1/overview/status")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/overview/activity")).andExpect(status().isUnauthorized());
    }
}
