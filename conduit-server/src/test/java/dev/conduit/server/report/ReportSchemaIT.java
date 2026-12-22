package dev.conduit.server.report;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V29 报表计划表结构（V0.6-C spec 5.1）：频率与星期、启用需下次触发时刻、范围二选一、定时运行每周期一条、
 * 手动运行同时至多一条未结束、级联删除与用户删除、租户过滤，实体经 Mapper 往返。
 */
class ReportSchemaIT extends IntegrationTestBase {

    private static final OffsetDateTime PERIOD = OffsetDateTime.of(2026, 12, 14, 0, 0, 0, 0, ZoneOffset.UTC);

    @Autowired
    ReportScheduleMapper schedules;

    @Autowired
    ReportRunMapper runs;

    private long projectId(long tenantId) {
        return jdbc.queryForObject("select id from project where tenant_id = ? and is_default", Long.class, tenantId);
    }

    private long siteId(long tenantId) {
        return jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenantId);
    }

    private long insertSchedule(long tenantId, String name, String frequency, Integer weekday, boolean enabled,
                                OffsetDateTime nextRunAt, Long projectId, Long siteId, Long ownerUserId) {
        return jdbc.queryForObject("""
                insert into report_schedule (tenant_id, scope_project_id, scope_site_id, name, type, frequency, weekday,
                    send_time, enabled, next_run_at, owner_user_id, created_by_name, updated_by_name)
                values (?, ?, ?, ?, 'ALARM_SUMMARY', ?, ?, '08:00', ?, ?, ?, 'tester', 'tester') returning id
                """, Long.class, tenantId, projectId, siteId, name, frequency, weekday, enabled, nextRunAt,
                ownerUserId);
    }

    /** 每日、停用的计划。 */
    private long daily(long tenantId) {
        return insertSchedule(tenantId, unique("r"), "DAILY", null, false, null, null, null, null);
    }

    private long insertRun(long tenantId, long scheduleId, String trigger, String state) {
        return jdbc.queryForObject("""
                insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label,
                    definition, state)
                values (?, ?, ?, ?, ?, '2026-12-14', '{}', ?) returning id
                """, Long.class, tenantId, scheduleId, trigger, PERIOD, PERIOD.plusDays(1), state);
    }

    private void assertViolates(String constraint, Runnable insert) {
        assertThatThrownBy(insert::run)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(constraint);
    }

    @Test
    void weeklyRequiresWeekday() {
        long tenant = createTenant("rp");
        insertSchedule(tenant, "周报", "WEEKLY", 1, false, null, null, null, null);
        assertViolates("ck_report_schedule_frequency",
                () -> insertSchedule(tenant, "缺星期", "WEEKLY", null, false, null, null, null, null));
        assertViolates("ck_report_schedule_frequency",
                () -> insertSchedule(tenant, "日报带星期", "DAILY", 1, false, null, null, null, null));
    }

    @Test
    void enabledRequiresNextRun() {
        long tenant = createTenant("rp");
        insertSchedule(tenant, "启用", "DAILY", null, true, PERIOD, null, null, null);
        assertViolates("ck_report_schedule_enabled",
                () -> insertSchedule(tenant, "缺时刻", "DAILY", null, true, null, null, null, null));
    }

    @Test
    void scopeAtMostOne() {
        long tenant = createTenant("rp");
        insertSchedule(tenant, "项目", "DAILY", null, false, null, projectId(tenant), null, null);
        insertSchedule(tenant, "站点", "DAILY", null, false, null, null, siteId(tenant), null);
        assertViolates("ck_report_schedule_scope", () -> insertSchedule(tenant, "两者", "DAILY", null, false, null,
                projectId(tenant), siteId(tenant), null));
    }

    @Test
    void scheduledRunUniquePerPeriod() {
        long tenant = createTenant("rp");
        long schedule = daily(tenant);
        insertRun(tenant, schedule, "SCHEDULED", "SENT");
        assertViolates("uk_report_run_scheduled", () -> insertRun(tenant, schedule, "SCHEDULED", "PENDING"));
        // 同一起点、不同终点（改频率后的周报）是另一个周期，允许
        jdbc.update("""
                insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label,
                    definition)
                values (?, ?, 'SCHEDULED', ?, ?, '2026-12-14~2026-12-20', '{}')
                """, tenant, schedule, PERIOD, PERIOD.plusDays(7));
        assertThat(jdbc.queryForObject("select count(*) from report_run where schedule_id = ? and trigger = 'SCHEDULED'",
                Long.class, schedule)).isEqualTo(2);
        insertRun(tenant, schedule, "MANUAL", "SENT");
        insertRun(tenant, schedule, "MANUAL", "SENT");
    }

    @Test
    void manualActiveUnique() {
        long tenant = createTenant("rp");
        long schedule = daily(tenant);
        insertRun(tenant, schedule, "MANUAL", "PENDING");
        assertViolates("uk_report_run_manual_active", () -> insertRun(tenant, schedule, "MANUAL", "PENDING"));
        assertViolates("uk_report_run_manual_active", () -> insertRun(tenant, schedule, "MANUAL", "GENERATING"));
        long other = daily(tenant);
        insertRun(tenant, other, "MANUAL", "READY");
        insertRun(tenant, other, "MANUAL", "PENDING");
    }

    @Test
    void deleteScheduleCascadesRuns() {
        long tenant = createTenant("rp");
        long user = userId(createUser(tenant, "TENANT_ADMIN", false));
        long schedule = daily(tenant);
        insertRun(tenant, schedule, "MANUAL", "SENT");
        jdbc.update("insert into report_schedule_recipient (tenant_id, schedule_id, user_id) values (?, ?, ?)",
                tenant, schedule, user);
        jdbc.update("delete from report_schedule where id = ?", schedule);
        assertThat(jdbc.queryForObject("select count(*) from report_run where schedule_id = ?", Long.class, schedule))
                .isZero();
        assertThat(jdbc.queryForObject("select count(*) from report_schedule_recipient where schedule_id = ?",
                Long.class, schedule)).isZero();
    }

    @Test
    void deleteUserCascadesRecipientAndNullsOwner() {
        long tenant = createTenant("rp");
        long user = userId(createUser(tenant, "TENANT_ADMIN", false));
        long schedule = insertSchedule(tenant, "负责人", "DAILY", null, false, null, null, null, user);
        jdbc.update("insert into report_schedule_recipient (tenant_id, schedule_id, user_id) values (?, ?, ?)",
                tenant, schedule, user);
        jdbc.update("delete from app_user where id = ?", user);
        assertThat(jdbc.queryForObject("select count(*) from report_schedule_recipient where schedule_id = ?",
                Long.class, schedule)).isZero();
        assertThat(jdbc.queryForObject("select owner_user_id from report_schedule where id = ?", Long.class,
                schedule)).isNull();
    }

    @Test
    void crossTenantReferencesRejectedByFk() {
        long t1 = createTenant("rp");
        long t2 = createTenant("rp");
        assertViolates("fk_report_schedule_project", () -> insertSchedule(t1, "跨项目", "DAILY", null, false, null,
                projectId(t2), null, null));
        assertViolates("fk_report_schedule_site", () -> insertSchedule(t1, "跨站点", "DAILY", null, false, null,
                null, siteId(t2), null));
        long schedule = daily(t1);
        assertViolates("fk_report_run_schedule", () -> insertRun(t2, schedule, "MANUAL", "PENDING"));
    }

    @Test
    void tenantFilterHidesOtherTenant() {
        long a = createTenant("rp");
        long b = createTenant("rp");
        long schedule = insertSchedule(a, "甲的计划", "DAILY", null, false, null, projectId(a), null, null);
        long run = insertRun(a, schedule, "MANUAL", "SENT");
        TenantContext.set(b);
        assertThat(schedules.selectList(null)).isEmpty();
        assertThat(schedules.selectById(schedule)).isNull();
        assertThat(runs.selectById(run)).isNull();
        assertThat(runs.selectContent(run)).isNull();
        assertThat(schedules.countByProject(projectId(a))).isZero();
        TenantContext.set(a);
        assertThat(schedules.selectList(null)).extracting(ReportSchedule::getId).containsExactly(schedule);
        assertThat(schedules.countByProject(projectId(a))).isEqualTo(1);
        assertThat(schedules.countBySite(siteId(a))).isZero();
        assertThat(schedules.lockTenant(a)).isEqualTo(a);
    }

    @Test
    void contentNotMapped() {
        long tenant = createTenant("rp");
        long run = insertRun(tenant, daily(tenant), "MANUAL", "SENT");
        TenantContext.set(tenant);
        assertThat(runs.selectContent(run)).isNull();
        byte[] bytes = {31, -117, 8, 0, 1, 2, 3};
        jdbc.update("update report_run set content = ? where id = ?", bytes, run);
        assertThat(runs.selectById(run)).isNotNull();
        assertThat(List.of(ReportRun.class.getDeclaredFields())).extracting(f -> f.getName())
                .doesNotContain("content");
        assertThat(runs.selectContent(run)).isEqualTo(bytes);
    }

    /** 实体经 Mapper 写入与分页读出：枚举、jsonb、text[]、time 与 trigger 列均可往返（含租户拦截器改写）。 */
    @Test
    void entitiesRoundTrip() throws Exception {
        long tenant = createTenant("rp");
        TenantContext.set(tenant);

        ReportSchedule s = new ReportSchedule();
        s.setTenantId(tenant);
        s.setName("遥测周报");
        s.setType(ReportType.TELEMETRY);
        s.setParams(new ObjectMapper().readTree("{\"productKey\":\"pk\"}"));
        s.setFrequency(ReportFrequency.WEEKLY);
        s.setWeekday(1);
        s.setSendTime(LocalTime.of(8, 30));
        s.setTimezone("Asia/Shanghai");
        s.setExtraEmails(List.of("a@example.com"));
        s.setEnabled(true);
        s.setNextRunAt(PERIOD);
        s.setOwnerImpersonated(false);
        s.setVersion(1);
        s.setCreatedByName("tester");
        s.setUpdatedByName("tester");
        schedules.insert(s);
        ReportSchedule back = schedules.selectPage(new Page<>(1, 10), null).getRecords().get(0);
        assertThat(back.getType()).isEqualTo(ReportType.TELEMETRY);
        assertThat(back.getFrequency()).isEqualTo(ReportFrequency.WEEKLY);
        assertThat(back.getSendTime()).isEqualTo(LocalTime.of(8, 30));
        assertThat(back.getParams()).isEqualTo(s.getParams());
        assertThat(back.getExtraEmails()).containsExactly("a@example.com");
        assertThat(back.getNextRunAt().toInstant()).isEqualTo(PERIOD.toInstant());
        assertThat(back.getCreatedAt()).isNotNull();

        ReportRun r = new ReportRun();
        r.setTenantId(tenant);
        r.setScheduleId(s.getId());
        r.setTrigger("MANUAL");
        r.setPeriodStart(PERIOD);
        r.setPeriodEnd(PERIOD.plusDays(7));
        r.setPeriodLabel("2026-12-14~2026-12-20");
        r.setDefinition(s.getParams());
        r.setReason(RunReason.NO_RECIPIENTS);
        runs.insert(r);
        ReportRun read = runs.selectPage(new Page<>(1, 10), null).getRecords().get(0);
        assertThat(read.getTrigger()).isEqualTo("MANUAL");
        // 未赋值的列取数据库缺省值
        assertThat(read.getState()).isEqualTo(RunState.PENDING);
        assertThat(read.getAttempts()).isZero();
        assertThat(read.getNextAttemptAt()).isNotNull();
        assertThat(read.getReason()).isEqualTo(RunReason.NO_RECIPIENTS);
        assertThat(read.getDefinition()).isEqualTo(s.getParams());
    }
}
