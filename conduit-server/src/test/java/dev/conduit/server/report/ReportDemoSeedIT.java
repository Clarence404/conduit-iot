package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * V30 报表计划演示数据（V0.6-C spec 12）：三个演示租户各一条停用、无负责人的计划；遥测参数取逆变器产品的启用设备；
 * 收件人为启用且有邮箱的用户（至多 20 个）加另填演示邮箱；重放种子不新增、不覆盖人工修改；启用后可立即运行。
 */
class ReportDemoSeedIT extends IntegrationTestBase {

    private static final String ALARM = "每日告警汇总";
    private static final String TELEMETRY = "光伏逆变器周报";
    private static final String DEVICES = "每日设备状态";
    private static final String INVERTER = "a84uiv3uvcdrlci5";

    @Autowired
    ObjectMapper json;

    private Map<String, Object> plan(String tenantCode, String name) {
        return jdbc.queryForMap("""
                select r.*, r.params::text as params_text, r.send_time::text as send_time_text,
                       array_to_string(r.extra_emails, ',') as extra_emails_text
                from report_schedule r join tenant t on t.id = r.tenant_id
                where t.code = ? and r.name = ?
                """, tenantCode, name);
    }

    private long id(Map<String, Object> plan) {
        return ((Number) plan.get("id")).longValue();
    }

    private List<Long> recipientIds(long scheduleId) {
        return jdbc.queryForList(
                "select user_id from report_schedule_recipient where schedule_id = ? order by user_id",
                Long.class, scheduleId);
    }

    private int planCount() {
        return jdbc.queryForObject("select count(*) from report_schedule where created_by_name = '演示数据'",
                Integer.class);
    }

    private static String seedSql() throws IOException {
        return StreamUtils.copyToString(new ClassPathResource("db/migration/V30__report_demo.sql").getInputStream(),
                StandardCharsets.UTF_8);
    }

    /** 删掉三条演示计划（收件人、运行记录级联删除）后重放种子，使后续用例看到全新的种子结果。 */
    private void reseed() throws IOException {
        jdbc.update("""
                delete from report_schedule r using tenant t where t.id = r.tenant_id
                  and t.code in ('huadong-power', 'xibei-energy', 'huanan-water') and r.name in (?, ?, ?)
                """, ALARM, TELEMETRY, DEVICES);
        jdbc.execute(seedSql());
    }

    private long tenantId(String code) {
        return jdbc.queryForObject("select id from tenant where code = ?", Long.class, code);
    }

    @Test
    void threeDisabledPlans() {
        record Expected(String tenant, String name, String type, String frequency, Integer weekday) {
        }
        for (Expected e : List.of(
                new Expected("huadong-power", ALARM, "ALARM_SUMMARY", "DAILY", null),
                new Expected("xibei-energy", TELEMETRY, "TELEMETRY", "WEEKLY", 1),
                new Expected("huanan-water", DEVICES, "DEVICE_STATUS", "DAILY", null))) {
            Map<String, Object> p = plan(e.tenant(), e.name());
            assertThat(p.get("type")).isEqualTo(e.type());
            assertThat(p.get("frequency")).isEqualTo(e.frequency());
            assertThat(p.get("weekday") == null ? null : ((Number) p.get("weekday")).intValue())
                    .isEqualTo(e.weekday());
            assertThat(p.get("send_time_text")).isEqualTo("08:00:00");
            assertThat(p.get("timezone")).isEqualTo("Asia/Shanghai");
            assertThat(p.get("scope_project_id")).isNull();
            assertThat(p.get("scope_site_id")).isNull();
            assertThat(p.get("enabled")).isEqualTo(false);
            assertThat(p.get("disabled_reason")).isEqualTo("NO_OWNER");
            assertThat(p.get("owner_user_id")).isNull();
            assertThat(p.get("owner_name")).isNull();
            assertThat(p.get("next_run_at")).isNull();
            assertThat(p.get("created_by_name")).isEqualTo("演示数据");
            assertThat(p.get("updated_by_name")).isEqualTo("演示数据");
        }
        assertThat(planCount()).isEqualTo(3);
    }

    @Test
    void telemetryParams() throws IOException {
        JsonNode params = json.readTree((String) plan("xibei-energy", TELEMETRY).get("params_text"));
        List<String> expected = jdbc.queryForList("""
                select d.device_key from device d join product p on p.id = d.product_id
                where p.product_key = ? and d.status = 'ENABLED' order by d.device_key limit 20
                """, String.class, INVERTER);
        List<String> keys = new ArrayList<>();
        params.get("deviceKeys").forEach(k -> keys.add(k.asText()));
        assertThat(keys).containsExactlyElementsOf(expected).hasSize(16)
                .noneMatch(k -> k.startsWith("demo-retired-"));
        assertThat(params.get("productKey").asText()).isEqualTo(INVERTER);
        assertThat(params.get("properties")).extracting(JsonNode::asText).containsExactly("pac", "eday");
        // 三条种子参数都能被接口的严格读取接受，且已是规范化形式
        for (Map<String, Object> p : jdbc.queryForList(
                "select type, params::text as params_text from report_schedule where created_by_name = '演示数据'")) {
            JsonNode stored = json.readTree((String) p.get("params_text"));
            assertThat(ReportRequestReader.params(json, ReportType.valueOf((String) p.get("type")), stored)
                    .toJson(json)).isEqualTo(stored);
        }
    }

    @Test
    void recipients() throws IOException {
        long tenant = tenantId("huadong-power");
        String prefix = unique("rcp");
        try {
            // 依 id 递增：停用、无邮箱、空白邮箱各一个（都不取），再 22 个合格用户（只取前 20）
            insertUser(tenant, prefix + "-off", "off@example.com", "DISABLED");
            insertUser(tenant, prefix + "-null", null, "ACTIVE");
            insertUser(tenant, prefix + "-blank", "  ", "ACTIVE");
            for (int i = 0; i < 22; i++) {
                insertUser(tenant, prefix + "-" + i, prefix + i + "@example.com", "ACTIVE");
            }
            reseed();

            List<Long> expected = jdbc.queryForList("""
                    select id from app_user where tenant_id = ? and status = 'ACTIVE'
                      and btrim(coalesce(email, '')) <> '' order by id limit 20
                    """, Long.class, tenant);
            assertThat(expected).hasSize(20);
            assertThat(recipientIds(id(plan("huadong-power", ALARM)))).containsExactlyElementsOf(expected);
            for (String[] p : new String[][]{{"huadong-power", ALARM}, {"xibei-energy", TELEMETRY},
                    {"huanan-water", DEVICES}}) {
                assertThat(plan(p[0], p[1]).get("extra_emails_text")).isEqualTo(p[0] + "-report@demo.conduit.local");
            }
        } finally {
            jdbc.update("delete from app_user where username like ?", prefix + "%");
            reseed();
        }
    }

    private void insertUser(long tenantId, String username, String email, String userStatus) {
        jdbc.update("insert into app_user (tenant_id, username, password_hash, role, email, status) "
                        + "values (?, ?, 'x', 'TENANT_VIEWER', ?, ?)",
                tenantId, username, email, userStatus);
    }

    @Test
    void idempotentAndKeepsManualEdits() throws IOException {
        long tenant = tenantId("huanan-water");
        String username = unique("idem");
        try {
            insertUser(tenant, username, "idem@example.com", "ACTIVE");
            long schedule = id(plan("huanan-water", DEVICES));
            jdbc.update("update report_schedule set description = '人工修改', updated_by_name = 'someone' where id = ?",
                    schedule);
            List<Long> before = recipientIds(schedule);

            jdbc.execute(seedSql());

            assertThat(planCount()).isEqualTo(3);
            Map<String, Object> after = plan("huanan-water", DEVICES);
            assertThat(id(after)).isEqualTo(schedule);
            assertThat(after.get("description")).isEqualTo("人工修改");
            assertThat(after.get("updated_by_name")).isEqualTo("someone");
            // 已存在的计划不补收件人（人工移除过的不会被加回）
            assertThat(recipientIds(schedule)).isEqualTo(before);
        } finally {
            jdbc.update("delete from app_user where username = ?", username);
            reseed();
        }
    }

    @Test
    void enableThenRunNow() throws Exception {
        String username = createUser(tenantId("xibei-energy"), Roles.TENANT_ADMIN, false);
        try {
            String token = bearer(login(username, TEST_PASSWORD));
            long schedule = id(plan("xibei-energy", TELEMETRY));
            Instant before = jdbc.queryForObject("select now()", Timestamp.class).toInstant();

            mvc.perform(post("/api/v1/report-schedules/{id}/enable", schedule)
                    .header(HttpHeaders.AUTHORIZATION, token)).andExpect(status().isOk());

            Map<String, Object> p = plan("xibei-energy", TELEMETRY);
            assertThat(p.get("enabled")).isEqualTo(true);
            assertThat(p.get("disabled_reason")).isNull();
            assertThat(((Number) p.get("owner_user_id")).longValue()).isEqualTo(userId(username));
            ZonedDateTime now = before.atZone(ZoneId.of("Asia/Shanghai"));
            ZonedDateTime next = now.with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
                    .withHour(8).withMinute(0).withSecond(0).withNano(0);
            if (!next.isAfter(now)) {
                next = next.plusWeeks(1);
            }
            assertThat(((Timestamp) p.get("next_run_at")).toInstant()).isEqualTo(next.toInstant());

            mvc.perform(post("/api/v1/report-schedules/{id}/run", schedule)
                    .header(HttpHeaders.AUTHORIZATION, token)).andExpect(status().isAccepted());
        } finally {
            reseed();
            jdbc.update("delete from app_user where username = ?", username);
        }
    }
}
