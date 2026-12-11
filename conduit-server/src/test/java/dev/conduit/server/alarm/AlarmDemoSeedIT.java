package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.thingmodel.DataType;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V23 告警演示数据（V0.5-B spec 9）：三个演示租户各一条演示规则（类型、级别、参数与物模型校验一致）；
 * 重复执行不重复插入；同名规则已存在（含人工改过）时不覆盖；演示租户中邮箱为空（null 或空白）的用户补演示邮箱，已有邮箱与非演示租户不改。
 */
class AlarmDemoSeedIT extends IntegrationTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String THRESHOLD_RULE = "绕组温度 > 90 ℃ 持续 3 分钟";
    private static final String OFFLINE_RULE = "水表离线超过 1 分钟";
    private static final String DAILY_RULE = "日发电量超过 50 kWh";

    /** 演示规则：租户编码、产品名、规则名、类型、级别、参数（JSON 文本）。 */
    private record Expected(String tenant, String product, String name, String type, String severity, String params) {
    }

    private static final List<Expected> RULES = List.of(
            new Expected("huadong-power", "变压器温控器", THRESHOLD_RULE, "THRESHOLD", "CRITICAL",
                    "{\"property\":\"oilTemp\",\"op\":\"GT\",\"value\":90,\"durationMinutes\":3,\"recoverMinutes\":0}"),
            new Expected("huanan-water", "智能水表", OFFLINE_RULE, "OFFLINE", "MAJOR",
                    "{\"offlineMinutes\":1}"),
            new Expected("xibei-energy", "光伏逆变器", DAILY_RULE, "DAILY", "MINOR",
                    "{\"property\":\"eday\",\"method\":\"DEVICE_TOTAL\",\"direction\":\"ABOVE\",\"limit\":50}"));

    @Test
    void threeDemoRulesAreSeededAndPassApiValidation() throws Exception {
        for (Expected e : RULES) {
            Map<String, Object> rule = jdbc.queryForMap("""
                    select r.*, p.name as product_name, r.params::text as params_text,
                           array_to_string(r.extra_emails, ',') as emails
                    from alarm_rule r join tenant t on t.id = r.tenant_id join product p on p.id = r.product_id
                    where t.code = ? and r.name = ?
                    """, e.tenant(), e.name());
            assertThat(rule.get("product_name")).isEqualTo(e.product());
            assertThat(rule.get("type")).isEqualTo(e.type());
            assertThat(rule.get("severity")).isEqualTo(e.severity());
            assertThat(rule.get("enabled")).isEqualTo(true);
            assertThat(rule.get("scope_project_id")).isNull();
            assertThat(rule.get("scope_site_id")).isNull();
            assertThat(rule.get("created_by_name")).isEqualTo("演示数据");
            assertThat((String) rule.get("emails")).isEqualTo(e.tenant() + "-alarm@demo.conduit.local");
            JsonNode params = JSON.readTree((String) rule.get("params_text"));
            assertThat(params).isEqualTo(JSON.readTree(e.params()));

            // 与接口同一套校验：属性存在于物模型、比较符与取值类型符合属性类型
            DataType propertyType = null;
            if (params.has("property")) {
                propertyType = DataType.valueOf(jdbc.queryForObject("""
                        select data_type from product_property where product_id = ? and identifier = ?
                        """, String.class, rule.get("product_id"), params.get("property").asText()));
            }
            RuleParams.parse(RuleType.valueOf(e.type()), params, propertyType);
        }
    }

    @Test
    void seedIsIdempotentAndSkipsManualRules() throws Exception {
        Integer rules = jdbc.queryForObject("select count(*) from alarm_rule", Integer.class);

        replay(() -> assertThat(jdbc.queryForObject("select count(*) from alarm_rule", Integer.class))
                .isEqualTo(rules));

        // 同名规则被人工改过（参数、级别、停用）：重放种子不覆盖、不新增
        Map<String, Object> before = jdbc.queryForMap("""
                select r.id, r.params::text as params, r.severity, r.enabled, r.version from alarm_rule r
                join tenant t on t.id = r.tenant_id where t.code = 'huadong-power' and r.name = ?
                """, THRESHOLD_RULE);
        long id = ((Number) before.get("id")).longValue();
        try {
            jdbc.update("""
                    update alarm_rule set params = '{"property":"oilTemp","op":"GT","value":75,"durationMinutes":5,"recoverMinutes":1}',
                           severity = 'MINOR', enabled = false, version = version + 1 where id = ?
                    """, id);

            replay(() -> { });

            Map<String, Object> after = jdbc.queryForMap(
                    "select params::text as params, severity, enabled from alarm_rule where id = ?", id);
            assertThat(JSON.readTree((String) after.get("params")).get("value").asInt()).isEqualTo(75);
            assertThat(after.get("severity")).isEqualTo("MINOR");
            assertThat(after.get("enabled")).isEqualTo(false);
            assertThat(jdbc.queryForObject("""
                    select count(*) from alarm_rule r join tenant t on t.id = r.tenant_id
                    where t.code = 'huadong-power' and r.name = ?
                    """, Integer.class, THRESHOLD_RULE)).isEqualTo(1);
        } finally {
            jdbc.update("update alarm_rule set params = ?::jsonb, severity = ?, enabled = ?, version = version + 1 "
                            + "where id = ?",
                    before.get("params"), before.get("severity"), before.get("enabled"), id);
        }
    }

    @Test
    void demoUsersWithoutEmailGetDemoAddressOthersUnchanged() throws Exception {
        long demoTenant = jdbc.queryForObject("select id from tenant where code = 'huanan-water'", Long.class);
        String blank = createUser(demoTenant, Roles.TENANT_ADMIN, false);
        String empty = createUser(demoTenant, Roles.TENANT_VIEWER, false);
        jdbc.update("update app_user set email = '  ' where username = ?", empty);
        String manual = createUser(demoTenant, Roles.TENANT_VIEWER, false);
        jdbc.update("update app_user set email = 'ops@example.com' where username = ?", manual);
        long otherTenant = createTenant("alarmseed");
        String outsider = createUser(otherTenant, Roles.TENANT_ADMIN, false);
        String platformEmail = jdbc.queryForObject("select email from app_user where username = ?", String.class,
                PLATFORM_ADMIN);
        replay(() -> {
            assertThat(email(blank)).isEqualTo(blank + "@demo.conduit.local");
            assertThat(email(empty)).isEqualTo(empty + "@demo.conduit.local");
            assertThat(email(manual)).isEqualTo("ops@example.com");
            assertThat(email(outsider)).isNull();
            assertThat(email(PLATFORM_ADMIN)).isEqualTo(platformEmail);
        });
    }

    /** 重放过程中执行的检查。 */
    @FunctionalInterface
    private interface Check {
        void run() throws Exception;
    }

    /**
     * 重放整个 V23 并在其后执行检查。重放会给演示租户里所有空邮箱用户（含其他测试建的、默认租户的 admin）补邮箱，
     * 检查之后把这些用户的邮箱改回原值（null 或空白），不影响收件人相关的测试。
     */
    private void replay(Check check) throws Exception {
        List<Map<String, Object>> blankBefore = jdbc.queryForList("""
                select u.id, u.email from app_user u join tenant t on t.id = u.tenant_id
                where t.code in ('default', 'huadong-power', 'huanan-water', 'xibei-energy')
                  and (u.email is null or btrim(u.email) = '')
                """);
        try {
            jdbc.execute(migration());
            check.run();
        } finally {
            for (Map<String, Object> row : blankBefore) {
                jdbc.update("update app_user set email = ? where id = ?", row.get("email"), row.get("id"));
            }
        }
    }

    private String email(String username) {
        return jdbc.queryForObject("select email from app_user where username = ?", String.class, username);
    }

    private static String migration() throws Exception {
        return StreamUtils.copyToString(new ClassPathResource("db/migration/V23__alarm_demo.sql").getInputStream(),
                StandardCharsets.UTF_8);
    }
}
