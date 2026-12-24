package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.report.ReportCalendar.Period;
import dev.conduit.server.report.ReportCalendar.Rule;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 报表计划接口（shadow 授权模式，租户管理员，V0.6-C spec 4、6.1、9.1、9.2）：创建视图、校验顺序与错误码、版本与重名、
 * 每租户上限、启停与负责人、修改时补入已到期的运行、立即运行的冲突、删除级联、运行记录列表、只读用户与租户删除级联。
 * 执行器在测试上下文中关闭，运行记录保持入队时的状态。
 */
class ReportScheduleApiIT extends IntegrationTestBase {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Autowired
    ObjectMapper json;

    @Autowired
    ReportScheduler scheduler;

    private long tenant;
    private String adminName;
    private String admin;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("rpt-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
    }

    // ------------------------------------------------------------ helpers

    /** 一个合法的日报请求体（全租户告警汇总，每天 08:00 上海）。 */
    private ObjectNode body(String name) {
        ObjectNode b = json.createObjectNode();
        b.put("name", name);
        b.put("type", "ALARM_SUMMARY");
        b.putObject("params");
        b.putObject("scope").put("type", "TENANT");
        b.put("frequency", "DAILY");
        b.put("sendTime", "08:00");
        b.put("timezone", "Asia/Shanghai");
        return b;
    }

    private ObjectNode body(String name, Consumer<ObjectNode> edit) {
        ObjectNode b = body(name);
        edit.accept(b);
        return b;
    }

    private ResultActions create(String token, JsonNode body) throws Exception {
        return mvc.perform(post("/api/v1/report-schedules").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }

    private ResultActions update(String token, long id, JsonNode body) throws Exception {
        return mvc.perform(put("/api/v1/report-schedules/{id}", id).header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body.toString()));
    }

    private ResultActions action(String token, long id, String verb) throws Exception {
        return mvc.perform(post("/api/v1/report-schedules/{id}/" + verb, id).header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions read(String token, String path, Object... args) throws Exception {
        return mvc.perform(get(path, args).header(HttpHeaders.AUTHORIZATION, token));
    }

    private JsonNode tree(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private long createOk(JsonNode body) throws Exception {
        return tree(create(admin, body).andExpect(status().isCreated())).path("id").asLong();
    }

    private void expectError(ResultActions r, int status, String code) throws Exception {
        r.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code));
    }

    private Instant dbNow() {
        return jdbc.queryForObject("select now()", Timestamp.class).toInstant();
    }

    private int runCount(long scheduleId) {
        return jdbc.queryForObject("select count(*) from report_run where schedule_id = ?", Integer.class, scheduleId);
    }

    /** 直接写库插入一个停用的计划（可无负责人），返回 id。 */
    private long insertDisabled(long tenantId, String name, String reason, Long ownerId) {
        return jdbc.queryForObject("""
                insert into report_schedule (tenant_id, name, type, params, frequency, send_time, timezone, enabled,
                    disabled_reason, owner_user_id, owner_name, created_by_name, updated_by_name)
                values (?, ?, 'DEVICE_STATUS', '{}', 'DAILY', '08:00', 'Asia/Shanghai', false, ?, ?, null, 'seed', 'seed')
                returning id
                """, Long.class, tenantId, name, reason, ownerId);
    }

    // ------------------------------------------------------------ tests

    @Test
    void createReturnsView() throws Exception {
        Instant before = dbNow();
        JsonNode v = tree(create(admin, body("告警日报")).andExpect(status().isCreated()));
        assertThat(v.path("name").asText()).isEqualTo("告警日报");
        assertThat(v.path("type").asText()).isEqualTo("ALARM_SUMMARY");
        assertThat(v.path("scope").path("type").asText()).isEqualTo("TENANT");
        assertThat(v.path("sendTime").asText()).isEqualTo("08:00");
        assertThat(v.path("enabled").asBoolean()).isTrue();
        assertThat(v.path("version").asInt()).isEqualTo(1);
        assertThat(v.path("ownerName").asText()).isEqualTo(adminName);
        assertThat(v.path("createdByName").asText()).isEqualTo(adminName);
        assertThat(v.path("permissions").path("manage").asBoolean()).isTrue();
        assertThat(v.path("permissions").path("download").asBoolean()).isTrue();
        assertThat(v.path("lastRun").isNull()).isTrue();
        Rule rule = new Rule(ReportFrequency.DAILY, null, LocalTime.of(8, 0), SHANGHAI);
        Instant expected = ReportCalendar.nextTriggerAfter(rule, before);
        assertThat(OffsetDateTime.parse(v.path("nextRunAt").asText()).toInstant()).isEqualTo(expected);
        assertThat(expected.atZone(SHANGHAI).toLocalTime()).isEqualTo(LocalTime.of(8, 0));
        Map<String, Object> row = jdbc.queryForMap(
                "select owner_user_id, owner_impersonated, owner_name from report_schedule where id = ?", v.path("id").asLong());
        assertThat(row.get("owner_user_id")).isEqualTo(userId(adminName));
        assertThat(row.get("owner_impersonated")).isEqualTo(false);
        // 列表同样可见
        read(admin, "/api/v1/report-schedules?keyword=告警日").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].name").value("告警日报"));
    }

    @Test
    void validationOrder() throws Exception {
        // 第 1 步：顶层 / scope / params 的未知字段，先于其他错误
        expectError(create(admin, body("名".repeat(65), b -> b.put("foo", 1))), 400, "UNKNOWN_FIELD");
        expectError(create(admin, body("a", b -> ((ObjectNode) b.get("scope")).put("x", 1))), 400, "UNKNOWN_FIELD");
        expectError(create(admin, body("a", b -> b.putObject("params").putArray("severity").add("MAJOR"))), 400,
                "UNKNOWN_FIELD");
        // 第 2 步：字段
        create(admin, body("名".repeat(65))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST")).andExpect(jsonPath("$.path").value("name"));
        create(admin, body("日\u0007报")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST")).andExpect(jsonPath("$.path").value("name"));
        create(admin, body("周报", b -> b.put("frequency", "WEEKLY"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST")).andExpect(jsonPath("$.path").value("weekday"));
        create(admin, body("日报", b -> b.put("weekday", 1))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST")).andExpect(jsonPath("$.path").value("weekday"));
        create(admin, body("日报", b -> b.put("sendTime", "8:00"))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.path").value("sendTime"));
        expectError(create(admin, body("日报", b -> b.put("timezone", "+08:00"))), 400, "INVALID_TIMEZONE");
        expectError(create(admin, body("日报", b -> {
            ArrayNode r = b.putArray("recipients");
            for (int i = 0; i < 21; i++) {
                r.add("u" + i);
            }
        })), 400, "TOO_MANY_RECIPIENTS");
        expectError(create(admin, body("日报", b -> {
            ArrayNode r = b.putArray("extraEmails");
            for (int i = 0; i < 11; i++) {
                r.add("a" + i + "@example.com");
            }
        })), 400, "INVALID_EMAIL");
        expectError(create(admin, body("日报", b -> b.putArray("extraEmails").add("not-an-email"))), 400, "INVALID_EMAIL");
        // 字段错误先于范围：名称非法 + 范围不存在 → 400
        expectError(create(admin, body("", b -> b.putObject("scope").put("projectCode", "no-such"))), 400,
                "INVALID_REQUEST");
        // 第 3 步：范围先于参数：范围不存在 + 参数非法 → 404
        expectError(create(admin, body("日报", b -> {
            b.putObject("scope").put("siteCode", "no-such");
            b.putObject("params").putArray("severities").add("FATAL");
        })), 404, "SCOPE_NOT_FOUND");
        // 第 4 步：参数先于收件人
        long otherTenant = createTenant("rpt-o-");
        String stranger = createUser(otherTenant, Roles.TENANT_ADMIN, false);
        create(admin, body("日报", b -> {
            b.putObject("params").putArray("severities").add("FATAL");
            b.putArray("recipients").add(stranger);
        })).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REPORT_PARAMS"))
                .andExpect(jsonPath("$.path").value("params.severities[0]"));
        // 第 5 步：他租户用户名
        create(admin, body("日报", b -> b.putArray("recipients").add(stranger))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("RECIPIENT_NOT_FOUND")).andExpect(jsonPath("$.username").value(stranger));

        // 遥测参数：TEXT 测点、其他产品的设备
        TestDevice d1 = createDevice(tenant, "ENABLED");
        TestDevice other = createDevice(tenant, "ENABLED");
        defineProperty(d1.productKey(), "temp", "DOUBLE", null, null);
        defineProperty(d1.productKey(), "label", "TEXT", null, null);
        Consumer<ObjectNode> telemetry = b -> b.put("type", "TELEMETRY");
        create(admin, body("遥测日报", telemetry.andThen(b -> {
            ObjectNode p = b.putObject("params");
            p.put("productKey", d1.productKey());
            p.putArray("deviceKeys").add(d1.deviceKey());
            p.putArray("properties").add("temp").add("label");
        }))).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REPORT_PARAMS"))
                .andExpect(jsonPath("$.path").value("params.properties[1]"));
        create(admin, body("遥测日报", telemetry.andThen(b -> {
            ObjectNode p = b.putObject("params");
            p.put("productKey", d1.productKey());
            p.putArray("deviceKeys").add(d1.deviceKey()).add(other.deviceKey());
            p.putArray("properties").add("temp");
        }))).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REPORT_PARAMS"))
                .andExpect(jsonPath("$.path").value("params.deviceKeys[1]"));
        create(admin, body("遥测日报", telemetry.andThen(b -> {
            ObjectNode p = b.putObject("params");
            p.put("productKey", "no-such-product");
            p.putArray("deviceKeys").add(d1.deviceKey());
            p.putArray("properties").add("temp");
        }))).andExpect(status().isBadRequest()).andExpect(jsonPath("$.path").value("params.productKey"));
        JsonNode ok = tree(create(admin, body("遥测日报", telemetry.andThen(b -> {
            ObjectNode p = b.putObject("params");
            p.put("productKey", d1.productKey());
            p.putArray("deviceKeys").add(d1.deviceKey());
            p.putArray("properties").add("temp");
        }))).andExpect(status().isCreated()));
        assertThat(ok.path("params").path("deviceKeys").get(0).asText()).isEqualTo(d1.deviceKey());
        assertThat(jdbc.queryForObject("select count(*) from report_schedule where tenant_id = ?", Integer.class, tenant))
                .isEqualTo(1);
    }

    @Test
    void recipientsAndEmailsSaved() throws Exception {
        String viewer = createUser(tenant, Roles.TENANT_VIEWER, false);
        jdbc.update("update app_user set display_name = '值班员', email = 'Ops@EXAMPLE.com' where username = ?", viewer);
        JsonNode v = tree(create(admin, body("日报", b -> {
            b.putArray("recipients").add(viewer).add(viewer);
            b.putArray("extraEmails").add("Boss@EXAMPLE.org").add("boss@example.org");
        })).andExpect(status().isCreated()));
        assertThat(v.path("recipients")).hasSize(1);
        assertThat(v.path("recipients").get(0).path("username").asText()).isEqualTo(viewer);
        assertThat(v.path("recipients").get(0).path("displayName").asText()).isEqualTo("值班员");
        assertThat(v.path("extraEmails")).hasSize(1);
        assertThat(jdbc.queryForObject("select tenant_id from report_schedule_recipient where schedule_id = ?",
                Long.class, v.path("id").asLong())).isEqualTo(tenant);
        // shadow 下候选人：租户内启用用户，带 hasEmail
        JsonNode candidates = tree(read(admin, "/api/v1/report-schedules/recipients?type=DEVICE_STATUS")
                .andExpect(status().isOk()));
        assertThat(candidates.findValuesAsText("username")).contains(adminName, viewer);
        for (JsonNode c : candidates) {
            if (c.path("username").asText().equals(viewer)) {
                assertThat(c.path("hasEmail").asBoolean()).isTrue();
            }
        }
        // 修改时整体替换收件人
        JsonNode upd = tree(update(admin, v.path("id").asLong(), body("日报", b -> b.put("expectedVersion", 1)))
                .andExpect(status().isOk()));
        assertThat(upd.path("recipients")).isEmpty();
        assertThat(upd.path("extraEmails")).isEmpty();
    }

    @Test
    void nameExists409() throws Exception {
        createOk(body("重名日报"));
        expectError(create(admin, body("重名日报")), 409, "REPORT_NAME_EXISTS");
        long other = createOk(body("另一个"));
        expectError(update(admin, other, body("重名日报", b -> b.put("expectedVersion", 1))), 409, "REPORT_NAME_EXISTS");
    }

    /** 重名：中文与迁移前逐字相同，英文为目录译文（国际化 A）。 */
    @Test
    void nameExistsEnglish() throws Exception {
        createOk(body("英文重名"));
        create(admin, body("英文重名")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPORT_NAME_EXISTS"))
                .andExpect(jsonPath("$.detail").value("报表名称已存在"));
        mvc.perform(post("/api/v1/report-schedules").header(HttpHeaders.AUTHORIZATION, admin)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                        .contentType(MediaType.APPLICATION_JSON).content(body("英文重名").toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPORT_NAME_EXISTS"))
                .andExpect(jsonPath("$.detail").value("A report with this name already exists"));
    }

    @Test
    void tooManySchedules409() throws Exception {
        for (int i = 0; i < 50; i++) {
            insertDisabled(tenant, "预置" + i, null, null);
        }
        expectError(create(admin, body("第五十一个")), 409, "TOO_MANY_SCHEDULES");
    }

    @Test
    void versionConflict409() throws Exception {
        long id = createOk(body("版本日报"));
        update(admin, id, body("版本日报", b -> b.put("expectedVersion", 7))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REPORT_VERSION_CONFLICT"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.updatedByName").value(adminName));
        // 缺 expectedVersion 或 scope 为 400
        update(admin, id, body("版本日报")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.path").value("expectedVersion"));
        update(admin, id, body("版本日报", b -> {
            b.remove("scope");
            b.put("expectedVersion", 1);
        })).andExpect(status().isBadRequest()).andExpect(jsonPath("$.path").value("scope"));
        JsonNode v = tree(update(admin, id, body("版本日报 2", b -> {
            b.put("expectedVersion", 1);
            b.put("description", "说明");
        })).andExpect(status().isOk()));
        assertThat(v.path("version").asInt()).isEqualTo(2);
        assertThat(v.path("description").asText()).isEqualTo("说明");
        // description 省略即清除
        v = tree(update(admin, id, body("版本日报 2", b -> b.put("expectedVersion", 2))).andExpect(status().isOk()));
        assertThat(v.path("description").isNull()).isTrue();
    }

    @Test
    void typeChange400() throws Exception {
        long id = createOk(body("类型日报"));
        update(admin, id, body("类型日报", b -> {
            b.put("type", "DEVICE_STATUS");
            b.put("expectedVersion", 1);
        })).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.path").value("type"));
    }

    @Test
    void disableClearsNextRun() throws Exception {
        long id = createOk(body("停用日报"));
        action(admin, id, "disable").andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.nextRunAt").value(nullValue()))
                .andExpect(jsonPath("$.disabledReason").value(nullValue()))
                .andExpect(jsonPath("$.version").value(2));
        assertThat(jdbc.queryForObject("select next_run_at from report_schedule where id = ?", Timestamp.class, id))
                .isNull();
        // 列表按启用状态筛选
        read(admin, "/api/v1/report-schedules?enabled=false").andExpect(jsonPath("$.total").value(1));
        read(admin, "/api/v1/report-schedules?enabled=true").andExpect(jsonPath("$.total").value(0));
        read(admin, "/api/v1/report-schedules?type=TELEMETRY").andExpect(jsonPath("$.total").value(0));
        expectError(read(admin, "/api/v1/report-schedules?type=NOPE"), 400, "INVALID_REQUEST");
    }

    @Test
    void enableSetsOwnerAndClearsReason() throws Exception {
        long id = insertDisabled(tenant, "演示日报", ReportSchedule.DISABLED_NO_OWNER, null);
        String other = createUser(tenant, Roles.TENANT_ADMIN, false);
        String otherToken = bearer(login(other, TEST_PASSWORD));
        read(otherToken, "/api/v1/report-schedules/{id}", id).andExpect(jsonPath("$.disabledReason").value("NO_OWNER"));
        Instant before = dbNow();
        JsonNode v = tree(action(otherToken, id, "enable").andExpect(status().isOk()));
        assertThat(v.path("enabled").asBoolean()).isTrue();
        assertThat(v.path("disabledReason").isNull()).isTrue();
        assertThat(v.path("ownerName").asText()).isEqualTo(other);
        assertThat(v.path("updatedByName").asText()).isEqualTo(other);
        Rule rule = new Rule(ReportFrequency.DAILY, null, LocalTime.of(8, 0), SHANGHAI);
        assertThat(OffsetDateTime.parse(v.path("nextRunAt").asText()).toInstant())
                .isEqualTo(ReportCalendar.nextTriggerAfter(rule, before));
        assertThat(jdbc.queryForObject("select owner_user_id from report_schedule where id = ?", Long.class, id))
                .isEqualTo(userId(other));
        // 启用时旧 next_run_at 为空，不补入队
        assertThat(runCount(id)).isZero();
    }

    @Test
    void updateBackfillsDueRunOnce() throws Exception {
        long id = createOk(body("补入日报"));
        jdbc.update("update report_schedule set next_run_at = now() - interval '1 minute' where id = ?", id);
        Instant now = dbNow();
        JsonNode v = tree(update(admin, id, body("补入日报（改）", b -> {
            b.put("sendTime", "09:30");
            b.put("expectedVersion", 1);
        })).andExpect(status().isOk()));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select trigger, period_start, period_end, period_label, definition::text as def from report_run where schedule_id = ?",
                id);
        assertThat(rows).hasSize(1);
        Map<String, Object> run = rows.get(0);
        assertThat(run.get("trigger")).isEqualTo("SCHEDULED");
        JsonNode def = json.readTree((String) run.get("def"));
        assertThat(def.path("name").asText()).isEqualTo("补入日报");
        Rule oldRule = new Rule(ReportFrequency.DAILY, null, LocalTime.of(8, 0), SHANGHAI);
        Period p = ReportCalendar.periodFor(oldRule, ReportCalendar.lastTriggerAtOrBefore(oldRule, now));
        assertThat(((Timestamp) run.get("period_start")).toInstant()).isEqualTo(p.start());
        assertThat(((Timestamp) run.get("period_end")).toInstant()).isEqualTo(p.end());
        assertThat(run.get("period_label")).isEqualTo(p.label());
        Rule newRule = new Rule(ReportFrequency.DAILY, null, LocalTime.of(9, 30), SHANGHAI);
        Instant next = OffsetDateTime.parse(v.path("nextRunAt").asText()).toInstant();
        assertThat(next).isEqualTo(ReportCalendar.nextTriggerAfter(newRule, now));
        // 调度器扫描不再新增（下次运行时刻已在将来）；同一周期再补一次也被唯一键挡住
        scheduler.enqueueDue();
        assertThat(runCount(id)).isEqualTo(1);
        jdbc.update("update report_schedule set next_run_at = now() - interval '1 minute', send_time = '08:00' where id = ?", id);
        update(admin, id, body("补入日报（改）", b -> {
            b.put("sendTime", "09:30");
            b.put("expectedVersion", 2);
        })).andExpect(status().isOk());
        assertThat(runCount(id)).isEqualTo(1);
    }

    @Test
    void runNowConflicts() throws Exception {
        long id = createOk(body("手动日报"));
        JsonNode run = tree(action(admin, id, "run").andExpect(status().isAccepted()));
        assertThat(run.path("trigger").asText()).isEqualTo("MANUAL");
        assertThat(run.path("state").asText()).isEqualTo("PENDING");
        assertThat(run.path("triggeredByName").asText()).isEqualTo(adminName);
        assertThat(run.path("canDownload").asBoolean()).isFalse();
        Rule rule = new Rule(ReportFrequency.DAILY, null, LocalTime.of(8, 0), SHANGHAI);
        assertThat(run.path("periodLabel").asText()).isEqualTo(ReportCalendar.periodFor(rule, dbNow()).label());
        expectError(action(admin, id, "run"), 409, "REPORT_RUN_IN_PROGRESS");
        jdbc.update("update report_run set state = 'READY' where id = ?", run.path("id").asLong());
        long second = tree(action(admin, id, "run").andExpect(status().isAccepted())).path("id").asLong();
        assertThat(runCount(id)).isEqualTo(2);
        // 列表与详情的 lastRun 是最近一次
        read(admin, "/api/v1/report-schedules/{id}", id).andExpect(jsonPath("$.lastRun.id").value((int) second))
                .andExpect(jsonPath("$.lastRun.state").value("PENDING"));
        read(admin, "/api/v1/report-schedules?keyword=手动").andExpect(jsonPath("$.items[0].lastRun.id").value((int) second));
    }

    @Test
    void runNowWithoutOwner409() throws Exception {
        long id = insertDisabled(tenant, "无负责人", ReportSchedule.DISABLED_NO_OWNER, null);
        expectError(action(admin, id, "run"), 409, "REPORT_OWNER_MISSING");
        assertThat(runCount(id)).isZero();
    }

    /**
     * 因负责人或范围失效被自动停用的计划：立即运行 409 REPORT_SCHEDULE_DISABLED、不入队、不改版本（负责人不变时结果必然再次跳过）；
     * 编辑保存（负责人改为保存者，仍停用）后停用原因作废，立即运行 202（最终审查修复 Minor 2）。
     */
    @Test
    void runNowOnAutoDisabledSchedule409() throws Exception {
        for (String reason : List.of(ReportSchedule.DISABLED_OWNER_DISABLED, ReportSchedule.DISABLED_OWNER_NO_ACCESS,
                ReportSchedule.DISABLED_SCOPE_NOT_FOUND)) {
            String name = "自动停用 " + reason;
            long id = insertDisabled(tenant, name, reason, userId(adminName));
            int version = jdbc.queryForObject("select version from report_schedule where id = ?", Integer.class, id);
            expectError(action(admin, id, "run"), 409, "REPORT_SCHEDULE_DISABLED");
            assertThat(runCount(id)).isZero();
            assertThat(jdbc.queryForObject("select version from report_schedule where id = ?", Integer.class, id))
                    .isEqualTo(version);

            update(admin, id, body(name, b -> {
                b.put("type", "DEVICE_STATUS");
                b.put("enabled", false);
                b.put("expectedVersion", version);
            })).andExpect(status().isOk()).andExpect(jsonPath("$.disabledReason").value(nullValue()));
            action(admin, id, "run").andExpect(status().isAccepted());
            assertThat(runCount(id)).isEqualTo(1);
        }
    }

    @Test
    void runNowOnDisabledSchedule202() throws Exception {
        long id = createOk(body("停用也可运行", b -> b.put("enabled", false)));
        read(admin, "/api/v1/report-schedules/{id}", id).andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.nextRunAt").value(nullValue()));
        action(admin, id, "run").andExpect(status().isAccepted());
        assertThat(runCount(id)).isEqualTo(1);
    }

    @Test
    void deleteCascadesRuns() throws Exception {
        String viewer = createUser(tenant, Roles.TENANT_VIEWER, false);
        long id = createOk(body("删除日报", b -> b.putArray("recipients").add(viewer)));
        action(admin, id, "run").andExpect(status().isAccepted());
        mvc.perform(delete("/api/v1/report-schedules/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNoContent());
        assertThat(runCount(id)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from report_schedule_recipient where schedule_id = ?",
                Integer.class, id)).isZero();
        read(admin, "/api/v1/report-schedules/{id}", id).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/report-schedules/{id}", id).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
    }

    @Test
    void runsListOrderAndChannelFlag() throws Exception {
        long id = createOk(body("记录日报"));
        String insert = """
                insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label,
                    definition, state, created_at, generated_at, row_count, size_bytes)
                values (?, ?, 'SCHEDULED', now() - (? || ' days')::interval, now() - (? || ' days')::interval + interval '1 day',
                    ?, '{}', ?, now() - (? || ' hours')::interval, cast(? as timestamptz), cast(? as int), cast(? as int))
                returning id
                """;
        long oldest = jdbc.queryForObject(insert, Long.class, tenant, id, "3", "3", "L3", "SENT", "30", null, 5, 100);
        long newest = jdbc.queryForObject(insert, Long.class, tenant, id, "1", "1", "L1", "READY", "1",
                Timestamp.from(Instant.now()), 5, 100);
        long middle = jdbc.queryForObject(insert, Long.class, tenant, id, "2", "2", "L2", "FAILED", "10", null, null, null);
        JsonNode page = tree(read(admin, "/api/v1/report-schedules/{id}/runs", id).andExpect(status().isOk()));
        assertThat(page.path("channelConfigured").asBoolean()).isFalse();
        assertThat(page.path("total").asInt()).isEqualTo(3);
        assertThat(page.path("items").findValuesAsText("id")).containsExactly(String.valueOf(newest),
                String.valueOf(middle), String.valueOf(oldest));
        assertThat(page.path("items").get(0).path("canDownload").asBoolean()).isTrue();
        assertThat(page.path("items").get(1).path("canDownload").asBoolean()).isFalse();
        assertThat(page.path("items").get(0).has("definition")).isFalse();
        read(admin, "/api/v1/report-schedules/{id}/runs?size=1&page=2", id)
                .andExpect(jsonPath("$.items[0].id").value((int) middle));
    }

    @Test
    void viewerReadOnly() throws Exception {
        long id = createOk(body("只读日报"));
        action(admin, id, "run").andExpect(status().isAccepted());
        String viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        read(viewer, "/api/v1/report-schedules").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].permissions.manage").value(false))
                .andExpect(jsonPath("$.items[0].permissions.download").value(true));
        read(viewer, "/api/v1/report-schedules/{id}", id).andExpect(status().isOk());
        read(viewer, "/api/v1/report-schedules/{id}/runs", id).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1));
        create(viewer, body("越权")).andExpect(status().isForbidden());
        action(viewer, id, "run").andExpect(status().isForbidden());
        action(viewer, id, "disable").andExpect(status().isForbidden());
        read(viewer, "/api/v1/report-schedules/recipients?type=ALARM_SUMMARY").andExpect(status().isForbidden());
        // 其他租户的计划不可见
        long otherTenant = createTenant("rpt-x-");
        long foreign = insertDisabled(otherTenant, "他租户", null, null);
        read(admin, "/api/v1/report-schedules/{id}", foreign).andExpect(status().isNotFound());
        action(admin, foreign, "enable").andExpect(status().isNotFound());
    }

    @Test
    void tenantDeleteCascadesSchedulesRunsAndRecipients() throws Exception {
        long t = createTenant("rpt-del-");
        long project = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '报表项目') returning id",
                Long.class, t, unique("p"));
        long user = userId(createUser(t, Roles.TENANT_VIEWER, false));
        long schedule = jdbc.queryForObject("""
                insert into report_schedule (tenant_id, scope_project_id, name, type, params, frequency, send_time,
                    timezone, enabled, next_run_at, created_by_name, updated_by_name)
                values (?, ?, '项目日报', 'DEVICE_STATUS', '{}', 'DAILY', '08:00', 'Asia/Shanghai', true, now(), 'seed', 'seed')
                returning id
                """, Long.class, t, project);
        jdbc.update("insert into report_schedule_recipient (tenant_id, schedule_id, user_id) values (?, ?, ?)", t, schedule, user);
        jdbc.update("""
                insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label, definition)
                values (?, ?, 'MANUAL', now() - interval '1 day', now(), 'x', '{}')
                """, t, schedule);
        String platform = bearer(loginAsPlatformAdmin());
        mvc.perform(delete("/api/v1/platform/tenants/{code}", tenantCode(t)).header(HttpHeaders.AUTHORIZATION, platform))
                .andExpect(status().isNoContent());
        for (String table : List.of("report_schedule", "report_schedule_recipient", "report_run")) {
            assertThat(jdbc.queryForObject("select count(*) from " + table + " where tenant_id = ?", Integer.class, t))
                    .as(table).isZero();
        }
    }
}
