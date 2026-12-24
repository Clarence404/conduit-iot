package dev.conduit.server.alarm;

import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 告警规则接口（shadow 授权模式，旧路径矩阵）：增删改查往返、版本、各错误码、每产品 50 条上限、
 * 租户管理员可管理而只读用户只能看、属性已不存在与活跃告警数、跨租户 404。每个测试用独立租户。
 */
class AlarmRuleApiIT extends IntegrationTestBase {

    @Autowired
    ThingModelCache thingModels;

    private long tenant;
    private String admin;
    private String viewer;
    private String productKey;
    private long productId;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("ar-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        productKey = unique("pk");
        productId = jdbc.queryForObject("insert into product (tenant_id, product_key, name) values (?, ?, '变压器温控器') returning id",
                Long.class, tenant, productKey);
        insertProperty(productKey, "oilTemp", "油温", "DOUBLE", "℃", 0.0, 200.0, 1, null);
        insertProperty(productKey, "running", "运行", "BOOL", null, null, null, null, null);
        insertProperty(productKey, "mode", "模式", "ENUM", null, null, null, null,
                "[{\"value\":0,\"label\":\"自动\"},{\"value\":1,\"label\":\"手动\"}]");
        insertProperty(productKey, "note", "备注", "TEXT", null, null, null, null, null);
    }

    private String threshold(String name, String extra) {
        return """
                {"name":"%s","type":"THRESHOLD","severity":"MAJOR","productKey":"%s",
                 "params":{"property":"oilTemp","op":"GT","value":90,"durationMinutes":3}%s}
                """.formatted(name, productKey, extra);
    }

    private ResultActions create(String token, String body) throws Exception {
        return mvc.perform(post("/api/v1/alarm-rules").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private long createdId(String body) throws Exception {
        return ((Number) JsonPath.read(create(admin, body).andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8), "$.id")).longValue();
    }

    private ResultActions update(long id, String body) throws Exception {
        return mvc.perform(put("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    @Test
    void createListUpdateDeleteRoundTrip() throws Exception {
        create(admin, threshold("油温过高", ",\"extraEmails\":[\"Ops@Example.com\",\"ops@example.com\"],\"description\":\"说明\""))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.propertyMissing").value(false))
                .andExpect(jsonPath("$.activeAlarmCount").value(0))
                .andExpect(jsonPath("$.params.recoverMinutes").value(0))
                .andExpect(jsonPath("$.extraEmails.length()").value(1))
                .andExpect(jsonPath("$.productKey").value(productKey));
        long id = jdbc.queryForObject("select id from alarm_rule where tenant_id = ?", Long.class, tenant);

        mvc.perform(get("/api/v1/alarm-rules").header(HttpHeaders.AUTHORIZATION, viewer).param("productKey", productKey))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].name").value("油温过高"));
        mvc.perform(get("/api/v1/alarm-rules").header(HttpHeaders.AUTHORIZATION, viewer).param("type", "OFFLINE"))
                .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/v1/alarm-rules").header(HttpHeaders.AUTHORIZATION, viewer).param("type", "BOGUS"))
                .andExpect(status().isBadRequest());

        update(id, threshold("油温严重过高", "").replace("MAJOR", "CRITICAL")).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2)).andExpect(jsonPath("$.name").value("油温严重过高"))
                .andExpect(jsonPath("$.severity").value("CRITICAL"));
        // 类型与产品不可改
        update(id, """
                {"name":"x","type":"OFFLINE","severity":"MAJOR","params":{"offlineMinutes":5}}
                """).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        update(id, threshold("x", "").replace(productKey, "other-product")).andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/alarm-rules/{id}/disable", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.version").value(3));
        mvc.perform(post("/api/v1/alarm-rules/{id}/disable", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.version").value(3));
        mvc.perform(post("/api/v1/alarm-rules/{id}/enable", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.enabled").value(true)).andExpect(jsonPath("$.version").value(4));

        mvc.perform(delete("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
    }

    @Test
    void validationErrorCodes() throws Exception {
        // 未知字段（拼错范围字段）
        create(admin, threshold("a", ",\"projectCod\":\"x\"")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        create(admin, threshold("a", "").replace("\"durationMinutes\":3", "\"durationMinutes\":3,\"foo\":1"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        // 字段
        create(admin, threshold("", "")).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        create(admin, threshold("a", "").replace("MAJOR", "SEVERE")).andExpect(status().isBadRequest());
        create(admin, threshold("a", "").replace("THRESHOLD", "NOPE")).andExpect(status().isBadRequest());
        create(admin, threshold("a", ",\"extraEmails\":[\"not-an-email\"]")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_EMAIL"));
        create(admin, threshold("a", ",\"extraEmails\":[" + "\"a@b.co\",".repeat(11) + "\"c@d.co\"]"))
                .andExpect(status().isBadRequest());
        // 产品、范围
        create(admin, threshold("a", "").replace(productKey, "no-such")).andExpect(status().isNotFound());
        create(admin, threshold("a", ",\"projectCode\":\"nope\"")).andExpect(status().isNotFound());
        create(admin, threshold("a", ",\"siteCode\":\"nope\"")).andExpect(status().isNotFound());
        create(admin, threshold("a", ",\"projectCode\":\"default\",\"siteCode\":\"default\"")).andExpect(status().isBadRequest());
        // 属性
        create(admin, threshold("a", "").replace("oilTemp", "ghost")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RULE_PROPERTY_INVALID"));
        create(admin, threshold("a", "").replace("oilTemp", "note")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RULE_PROPERTY_INVALID"));
        // 参数
        create(admin, threshold("a", "").replace("\"durationMinutes\":3", "\"durationMinutes\":1441"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_RULE_PARAMS"));
        create(admin, threshold("a", "").replace("oilTemp", "running").replace("\"value\":90", "\"value\":true"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_RULE_PARAMS"));
        create(admin, threshold("a", "").replace("oilTemp", "mode").replace("\"GT\"", "\"EQ\"").replace("\"value\":90", "\"value\":7"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_RULE_PARAMS"));
        create(admin, """
                {"name":"离线","type":"OFFLINE","severity":"MINOR","productKey":"%s","params":{"offlineMinutes":0}}
                """.formatted(productKey)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_RULE_PARAMS"));
        create(admin, """
                {"name":"日累计","type":"DAILY","severity":"MINOR","productKey":"%s",
                 "params":{"property":"running","method":"SUM","direction":"ABOVE","limit":10}}
                """.formatted(productKey)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RULE_PROPERTY_INVALID"));
        assertThat(jdbc.queryForObject("select count(*) from alarm_rule where tenant_id = ?", Integer.class, tenant)).isZero();
        // 合法的离线与按日规则
        create(admin, """
                {"name":"离线","type":"OFFLINE","severity":"MINOR","productKey":"%s","params":{"offlineMinutes":30}}
                """.formatted(productKey)).andExpect(status().isCreated())
                .andExpect(jsonPath("$.propertyMissing").value(false));
        create(admin, """
                {"name":"日累计","type":"DAILY","severity":"MINOR","productKey":"%s",
                 "params":{"property":"oilTemp","method":"SUM","direction":"ABOVE","limit":10}}
                """.formatted(productKey)).andExpect(status().isCreated());
    }

    /** 版本冲突：中文与迁移前一致，英文按 Accept-Language 生成（国际化 A）。 */
    @Test
    void versionConflictEnglish() throws Exception {
        long id = createdId(threshold("油温过高", ""));
        // 直接改库制造并发修改：update 读到旧版本后条件 UPDATE 落空
        jdbc.execute("""
                create or replace function bump_rule_version() returns trigger as $$
                begin
                    if new.name = 'race' then return null; end if;
                    return new;
                end $$ language plpgsql""");
        jdbc.execute("create trigger bump_rule_version before update on alarm_rule "
                + "for each row execute function bump_rule_version()");
        try {
            update(id, threshold("race", "")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("RULE_VERSION_CONFLICT"))
                    .andExpect(jsonPath("$.detail").value("规则已被他人修改，请刷新后重试"));
            mvc.perform(put("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, admin)
                            .header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                            .contentType(MediaType.APPLICATION_JSON).content(threshold("race", "")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("RULE_VERSION_CONFLICT"))
                    .andExpect(jsonPath("$.detail")
                            .value("The rule was modified by someone else; refresh and try again"));
        } finally {
            jdbc.execute("drop trigger bump_rule_version on alarm_rule");
            jdbc.execute("drop function bump_rule_version()");
        }
    }

    /** 参数错误：英文 detail 不含中文（国际化 A）。 */
    @Test
    void invalidParamsEnglish() throws Exception {
        String body = threshold("a", "").replace("\"durationMinutes\":3", "\"durationMinutes\":1441");
        create(admin, body).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("durationMinutes 须是 0～1440 的整数"));
        String response = mvc.perform(post("/api/v1/alarm-rules").header(HttpHeaders.AUTHORIZATION, admin)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_RULE_PARAMS"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String detail = JsonPath.read(response, "$.detail");
        assertThat(detail).isEqualTo("durationMinutes must be an integer between 0 and 1440")
                .doesNotContainPattern("\\p{IsHan}");
    }

    @Test
    void fiftyFirstRuleOnProductIs409() throws Exception {
        for (int i = 0; i < 50; i++) {
            jdbc.update("insert into alarm_rule (tenant_id, product_id, name, type, severity, params) "
                    + "values (?, ?, ?, 'OFFLINE', 'MINOR', '{\"offlineMinutes\":5}'::jsonb)", tenant, productId, "r" + i);
        }
        create(admin, threshold("第 51 条", "")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_RULES"));
        assertThat(jdbc.queryForObject("select count(*) from alarm_rule where tenant_id = ?", Integer.class, tenant))
                .isEqualTo(50);
    }

    @Test
    void tenantLimitIs409() throws Exception {
        for (int p = 0; p < 4; p++) {
            long pid = jdbc.queryForObject("insert into product (tenant_id, product_key, name) values (?, ?, 'p') returning id",
                    Long.class, tenant, unique("pk"));
            for (int i = 0; i < 50; i++) {
                jdbc.update("insert into alarm_rule (tenant_id, product_id, name, type, severity, params) "
                        + "values (?, ?, ?, 'OFFLINE', 'MINOR', '{\"offlineMinutes\":5}'::jsonb)", tenant, pid, "r" + i);
            }
        }
        create(admin, threshold("超租户上限", "")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_RULES"));
    }

    @Test
    void shadowModeTenantAdminManagesViewerReads() throws Exception {
        long id = createdId(threshold("油温过高", ""));
        mvc.perform(get("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.permissions").doesNotExist());
        create(viewer, threshold("x", "")).andExpect(status().isForbidden());
        update(id, threshold("x", "")).andExpect(status().isOk());
        mvc.perform(put("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, viewer)
                .contentType(MediaType.APPLICATION_JSON).content(threshold("y", ""))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/alarm-rules/{id}/disable", id).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("select count(*) from alarm_rule where id = ?", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void propertyMissingAndActiveAlarmCountInView() throws Exception {
        long id = createdId(threshold("油温过高", ""));
        TestDevice d = createDevice(tenant, "ENABLED");
        long deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
        long devProduct = jdbc.queryForObject("select product_id from device where id = ?", Long.class, deviceId);
        for (String status : new String[]{"ACTIVE", "RECOVERED"}) {
            jdbc.update("""
                    insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                    values (?, ?, '油温过高', 'THRESHOLD', 'MAJOR', ?, ?, ?, now())
                    """, tenant, id, devProduct, deviceId, status);
        }
        mvc.perform(get("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(jsonPath("$.activeAlarmCount").value(1)).andExpect(jsonPath("$.propertyMissing").value(false));
        // 物模型后来删掉该属性：规则保留，视图标「属性已不存在」（物模型缓存最长 60 秒，这里主动清）
        jdbc.update("delete from product_property where product_id = ? and identifier = 'oilTemp'", productId);
        thingModels.evict(productKey);
        mvc.perform(get("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.propertyMissing").value(true));
    }

    @Test
    void otherTenantCannotSeeRule() throws Exception {
        long id = createdId(threshold("油温过高", ""));
        long other = createTenant("ar-");
        String otherAdmin = bearer(login(createUser(other, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, otherAdmin))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/alarm-rules/{id}", id).header(HttpHeaders.AUTHORIZATION, otherAdmin))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/alarm-rules").header(HttpHeaders.AUTHORIZATION, otherAdmin))
                .andExpect(jsonPath("$.total").value(0));
    }
}
