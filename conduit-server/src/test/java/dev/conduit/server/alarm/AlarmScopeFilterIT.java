package dev.conduit.server.alarm;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 告警列表的项目 / 站点 / 资产筛选（V0.6-A spec 4.3，shadow 授权模式）：按告警设备的<b>当前</b>归属过滤，
 * 设备移到别的站点后其告警随之出现在新站点的筛选中；资产缺省含后代，includeDescendants=false 只含直接挂在资产上的设备；
 * 范围参数至多一个。
 * <p>每个测试用独立租户：项目 P（站点 S1、S2），S1 下资产链 A → A1。设备 s1（S1 直挂）、a（A）、a1（A1）、s2（S2），
 * 每台一条活跃告警。
 */
class AlarmScopeFilterIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String project;
    private String s1;
    private String s2;
    private String assetA;
    private long ruleId;
    private final Map<String, Long> alarmOf = new HashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("asf-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        String productKey = unique("pk");
        long productId = jdbc.queryForObject("insert into product (tenant_id, product_key, name) values (?, ?, '变压器温控器（筛选）') returning id",
                Long.class, tenant, productKey);
        ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', '{"offlineMinutes":5}'::jsonb) returning id
                """, Long.class, tenant, productId);
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '华东电力运维') returning id",
                Long.class, tenant, project);
        s1 = unique("s");
        s2 = unique("s");
        long s1Id = site(projectId, s1, "华东一号配电站");
        long s2Id = site(projectId, s2, "华东二号配电站");
        assetA = unique("a");
        long aId = asset(s1Id, null, assetA, "1号变压器室");
        long a1Id = asset(s1Id, aId, unique("a"), "1号变压器");
        for (Object[] d : new Object[][]{{"s1", s1Id, null}, {"a", s1Id, aId}, {"a1", s1Id, a1Id}, {"s2", s2Id, null}}) {
            String label = (String) d[0];
            long deviceId = jdbc.queryForObject("""
                    insert into device (tenant_id, product_id, site_id, asset_id, device_key, name, secret_hash, secret_salt, status)
                    values (?, ?, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED') returning id
                    """, Long.class, tenant, productId, d[1], d[2], key(label), "温控器 " + label);
            alarmOf.put(label, jdbc.queryForObject("""
                    insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                    values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, 'ACTIVE', now() - interval '1 hour') returning id
                    """, Long.class, tenant, ruleId, productId, deviceId));
        }
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from alarm where tenant_id = ?", tenant);
        jdbc.update("delete from alarm_rule where tenant_id = ?", tenant);
        jdbc.update("delete from device where tenant_id = ?", tenant);
        jdbc.update("delete from asset where tenant_id = ?", tenant);
        jdbc.update("delete from product where tenant_id = ?", tenant);
    }

    private long site(long projectId, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, name);
    }

    private long asset(long site, Long parent, String code, String name) {
        return jdbc.queryForObject("insert into asset (tenant_id, site_id, parent_id, code, name, type) "
                + "values (?, ?, ?, ?, ?, 'AREA') returning id", Long.class, tenant, site, parent, code, name);
    }

    private String key(String label) {
        return "t" + tenant + "-" + label;
    }

    private ResultActions list(String... kv) throws Exception {
        var req = get("/api/v1/alarms").header(HttpHeaders.AUTHORIZATION, admin).param("size", "100");
        for (int i = 0; i < kv.length; i += 2) {
            req.param(kv[i], kv[i + 1]);
        }
        return mvc.perform(req);
    }

    /** 列出的告警 id。 */
    private List<Long> listed(String... kv) throws Exception {
        String body = list(kv).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        List<Number> ids = JsonPath.read(body, "$.items[*].id");
        return ids.stream().map(Number::longValue).toList();
    }

    private List<Long> alarms(String... labels) {
        return java.util.Arrays.stream(labels).map(alarmOf::get).toList();
    }

    @Test
    void alarmsFollowDeviceCurrentSite() throws Exception {
        assertThat(listed("projectCode", project)).containsExactlyInAnyOrderElementsOf(alarms("s1", "a", "a1", "s2"));
        assertThat(listed("siteCode", s1)).containsExactlyInAnyOrderElementsOf(alarms("s1", "a", "a1"));
        assertThat(listed("siteCode", s2)).containsExactlyInAnyOrderElementsOf(alarms("s2"));

        // 经批量调整归属把 s1 移到 S2：告警按设备当前站点出现在 S2 的筛选中
        mvc.perform(post("/api/v1/devices/assignment/batch").header(HttpHeaders.AUTHORIZATION, admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"deviceKeys\":[\"%s\"],\"siteCode\":\"%s\"}".formatted(key("s1"), s2)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.changed").value(1));
        assertThat(listed("siteCode", s2)).containsExactlyInAnyOrderElementsOf(alarms("s1", "s2"));
        assertThat(listed("siteCode", s1)).containsExactlyInAnyOrderElementsOf(alarms("a", "a1"));
        // 与其他筛选组合
        assertThat(listed("siteCode", s2, "deviceKey", key("s2"))).containsExactlyElementsOf(alarms("s2"));
        list("siteCode", s2, "size", "1").andExpect(jsonPath("$.total").value(2));
    }

    @Test
    void assetDirectOnly() throws Exception {
        assertThat(listed("assetCode", assetA)).containsExactlyInAnyOrderElementsOf(alarms("a", "a1"));
        assertThat(listed("assetCode", assetA, "includeDescendants", "true"))
                .containsExactlyInAnyOrderElementsOf(alarms("a", "a1"));
        assertThat(listed("assetCode", assetA, "includeDescendants", "false")).containsExactlyElementsOf(alarms("a"));
    }

    @Test
    void twoScopeParamsRejected() throws Exception {
        list("siteCode", s1, "assetCode", assetA).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        list("projectCode", project, "siteCode", s1).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        list("siteCode", "no-such-site").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ORGANIZATION_NOT_FOUND"));
    }
}
