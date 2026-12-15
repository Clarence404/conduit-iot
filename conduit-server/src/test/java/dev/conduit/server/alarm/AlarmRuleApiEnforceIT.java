package dev.conduit.server.alarm;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的告警规则（spec 8）：规则列表只含范围与调用者 alarm.read 范围有交集的规则（全产品规则人人可见）；
 * 写操作按规则范围要求 rule.manage（全产品规则要租户级），越界 404。
 * <p>每个测试用独立租户：项目 PA（站点 A1、A2）、项目 PB（站点 B1）；规则：全产品 T、PA 项目 RP、站点 R1（A1）、R2（A2）、RB（PB）。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class AlarmRuleApiEnforceIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String productKey;
    private String pa;
    private String pb;
    private String a1;
    private String a2;
    private long ruleT;
    private long ruleP;
    private long rule1;
    private long rule2;
    private long ruleB;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("are-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        pa = unique("p");
        pb = unique("p");
        long paId = project(pa);
        long pbId = project(pb);
        a1 = unique("s");
        a2 = unique("s");
        site(paId, a1);
        site(paId, a2);
        site(pbId, unique("s"));
        productKey = unique("pk");
        jdbc.update("insert into product (tenant_id, product_key, name) values (?, ?, '告警授权产品')", tenant, productKey);
        insertProperty(productKey, "oilTemp", "油温", "DOUBLE", "℃", 0.0, 200.0, 1, null);
        ruleT = rule("全产品", "");
        ruleP = rule("项目甲", ",\"projectCode\":\"" + pa + "\"");
        rule1 = rule("站点 A1", ",\"siteCode\":\"" + a1 + "\"");
        rule2 = rule("站点 A2", ",\"siteCode\":\"" + a2 + "\"");
        ruleB = rule("项目乙", ",\"projectCode\":\"" + pb + "\"");
    }

    private long project(String code) {
        return jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, ?) returning id",
                Long.class, tenant, code, "项目 " + code);
    }

    private void site(long project, String code) {
        jdbc.update("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?)", tenant, project, code, "站点 " + code);
    }

    private String body(String name, String extra) {
        return """
                {"name":"%s","type":"THRESHOLD","severity":"MAJOR","productKey":"%s",
                 "params":{"property":"oilTemp","op":"GT","value":90,"durationMinutes":3}%s}
                """.formatted(name, productKey, extra);
    }

    private ResultActions create(String token, String body) throws Exception {
        return mvc.perform(post("/api/v1/alarm-rules").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private long rule(String name, String extra) throws Exception {
        return ((Number) JsonPath.read(create(admin, body(name, extra)).andExpect(status().isCreated()).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id")).longValue();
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

    private String projectRole(String role, String project) throws Exception {
        return member("[{\"roleKey\":\"%s\",\"scopeType\":\"PROJECT\",\"projectCode\":\"%s\"}]".formatted(role, project));
    }

    private ResultActions read(String token, String path, Object... args) throws Exception {
        return mvc.perform(get(path, args).header(HttpHeaders.AUTHORIZATION, token));
    }

    private static int id(long v) {
        return (int) v;
    }

    @Test
    void viewerCannotCreateAndSeesOnlyScopedRules() throws Exception {
        read(admin, "/api/v1/alarm-rules").andExpect(jsonPath("$.total").value(5));

        String siteViewer = siteRole("VIEWER", a1);
        // 全产品规则、包含本站点的项目规则、本站点规则可见；其他站点与其他项目的规则不可见
        read(siteViewer, "/api/v1/alarm-rules").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[*].id", containsInAnyOrder(id(ruleT), id(ruleP), id(rule1))))
                .andExpect(jsonPath("$.items[0].permissions", empty()));
        read(siteViewer, "/api/v1/alarm-rules/{id}", rule2).andExpect(status().isNotFound());
        read(siteViewer, "/api/v1/alarm-rules/{id}", ruleB).andExpect(status().isNotFound());
        read(siteViewer, "/api/v1/alarm-rules/{id}", ruleT).andExpect(status().isOk());
        // 创建与写操作 404
        create(siteViewer, body("x", "")).andExpect(status().isNotFound());
        create(siteViewer, body("x", ",\"siteCode\":\"" + a1 + "\"")).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/alarm-rules/{id}", rule1).header(HttpHeaders.AUTHORIZATION, siteViewer))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/alarm-rules/{id}/disable", ruleT).header(HttpHeaders.AUTHORIZATION, siteViewer))
                .andExpect(status().isNotFound());

        String otherSite = siteRole("VIEWER", a2);
        read(otherSite, "/api/v1/alarm-rules").andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[*].id", containsInAnyOrder(id(ruleT), id(ruleP), id(rule2))));
        // 项目级只读：看到全产品规则、本项目与其下站点的规则
        String projectViewer = projectRole("VIEWER", pa);
        read(projectViewer, "/api/v1/alarm-rules").andExpect(jsonPath("$.total").value(4))
                .andExpect(jsonPath("$.items[*].id", containsInAnyOrder(id(ruleT), id(ruleP), id(rule1), id(rule2))));
    }

    @Test
    void projectAdminCannotCreateTenantWideRule() throws Exception {
        String projectAdmin = projectRole("PROJECT_ADMIN", pa);
        create(projectAdmin, body("全产品", "")).andExpect(status().isNotFound());
        create(projectAdmin, body("项目乙", ",\"projectCode\":\"" + pb + "\"")).andExpect(status().isNotFound());
        create(projectAdmin, body("甲项目", ",\"projectCode\":\"" + pa + "\"")).andExpect(status().isCreated())
                .andExpect(jsonPath("$.permissions", containsInAnyOrder("rule.manage")));
        create(projectAdmin, body("站点", ",\"siteCode\":\"" + a2 + "\"")).andExpect(status().isCreated());

        // 全产品规则只读可见，不可改、不可删；项目内的规则可改可删
        read(projectAdmin, "/api/v1/alarm-rules/{id}", ruleT).andExpect(status().isOk())
                .andExpect(jsonPath("$.permissions", empty()));
        mvc.perform(put("/api/v1/alarm-rules/{id}", ruleT).header(HttpHeaders.AUTHORIZATION, projectAdmin)
                .contentType(MediaType.APPLICATION_JSON).content(body("改", ""))).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/alarm-rules/{id}", ruleT).header(HttpHeaders.AUTHORIZATION, projectAdmin))
                .andExpect(status().isNotFound());
        read(projectAdmin, "/api/v1/alarm-rules/{id}", rule1).andExpect(jsonPath("$.permissions", containsInAnyOrder("rule.manage")));
        // 不能把项目内规则改成全产品规则
        mvc.perform(put("/api/v1/alarm-rules/{id}", rule1).header(HttpHeaders.AUTHORIZATION, projectAdmin)
                .contentType(MediaType.APPLICATION_JSON).content(body("改", ""))).andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/alarm-rules/{id}", rule1).header(HttpHeaders.AUTHORIZATION, projectAdmin)
                .contentType(MediaType.APPLICATION_JSON).content(body("改站点", ",\"siteCode\":\"" + a2 + "\"")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));
        mvc.perform(delete("/api/v1/alarm-rules/{id}", rule2).header(HttpHeaders.AUTHORIZATION, projectAdmin))
                .andExpect(status().isNoContent());
        // 其他项目的规则看不到也动不了
        read(projectAdmin, "/api/v1/alarm-rules/{id}", ruleB).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/alarm-rules/{id}", ruleB).header(HttpHeaders.AUTHORIZATION, projectAdmin))
                .andExpect(status().isNotFound());
        // 租户管理员（租户级）全部可管
        read(admin, "/api/v1/alarm-rules/{id}", ruleT).andExpect(jsonPath("$.permissions", containsInAnyOrder("rule.manage")));
    }

    @Test
    void operatorHasNoRuleManage() throws Exception {
        String operator = projectRole("OPERATOR", pa);
        read(operator, "/api/v1/alarm-rules").andExpect(status().isOk());
        create(operator, body("x", ",\"projectCode\":\"" + pa + "\"")).andExpect(status().isNotFound());
    }
}
