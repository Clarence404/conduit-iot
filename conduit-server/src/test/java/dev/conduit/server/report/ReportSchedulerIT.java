package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.report.ReportCalendar.Period;
import dev.conduit.server.report.ReportCalendar.Rule;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ReportScheduleSystemMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 报表定时入队与保留清理（V0.6-C spec 5.2、5.6）。执行器在测试上下文中关闭，这里手动调用 {@link ReportScheduler#enqueueDue}。
 * 入队按数据库 now() 判定到期，测试计划的发送时刻取「数据库当前时刻（上海）往前 2 小时」，使最近一次与下一次触发都离现在足够远，
 * 期望值用 {@link ReportCalendar} 按测试前读到的数据库时刻计算即可确定。
 */
class ReportSchedulerIT extends IntegrationTestBase {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Autowired
    ReportScheduler scheduler;

    @Autowired
    ReportScheduleSystemMapper systemMapper;

    @Autowired
    ReportRunMapper runMapper;

    @Autowired
    ReportProperties props;

    @Autowired
    ObjectMapper json;

    @Autowired
    PlatformTransactionManager txManager;

    @Autowired
    Clock clock;

    @Autowired
    ReportGenerationWorker generationWorker;
    @Autowired
    ReportSendWorker sendWorker;

    private Instant dbNow() {
        return jdbc.queryForObject("select now()", Timestamp.class).toInstant();
    }

    /** 离现在约 2 小时之前的整分钟（上海本地时刻），作为日报的发送时刻。 */
    private LocalTime sendTime() {
        return dbNow().atZone(SHANGHAI).minusHours(2).toLocalTime().truncatedTo(ChronoUnit.MINUTES);
    }

    private long siteId(long tenantId) {
        return jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenantId);
    }

    /** 插入一条启用的日报（上海时区），next_run_at 为 now() + offset（SQL interval 文本）。 */
    private long insertDaily(long tenantId, String name, LocalTime sendTime, String nextRunOffset, Long siteId) {
        return jdbc.queryForObject("""
                insert into report_schedule (tenant_id, scope_site_id, name, type, params, frequency, send_time,
                    timezone, enabled, next_run_at, created_by_name, updated_by_name)
                values (?, ?, ?, 'ALARM_SUMMARY', '{"severities":["CRITICAL"]}', 'DAILY', ?, 'Asia/Shanghai', true,
                    now() + cast(? as interval), 'tester', 'tester') returning id
                """, Long.class, tenantId, siteId, name, sendTime, nextRunOffset);
    }

    private List<Map<String, Object>> scheduledRuns(long scheduleId) {
        return jdbc.queryForList("""
                select * from report_run where schedule_id = ? and trigger = 'SCHEDULED' order by period_start
                """, scheduleId);
    }

    private Instant nextRunAt(long scheduleId) {
        return jdbc.queryForObject("select next_run_at from report_schedule where id = ?", Timestamp.class,
                scheduleId).toInstant();
    }

    private static Instant instant(Object ts) {
        return ((Timestamp) ts).toInstant();
    }

    @Test
    void enqueueDueInsertsOneRun() {
        long tenant = createTenant("rs");
        LocalTime at = sendTime();
        long schedule = insertDaily(tenant, "日报", at, "-1 minute", null);
        Rule rule = new Rule(ReportFrequency.DAILY, null, at, SHANGHAI);
        Instant now = dbNow();

        assertThat(scheduler.enqueueDue()).isGreaterThanOrEqualTo(1);

        List<Map<String, Object>> runs = scheduledRuns(schedule);
        assertThat(runs).hasSize(1);
        Map<String, Object> run = runs.get(0);
        Period expected = ReportCalendar.periodFor(rule, ReportCalendar.lastTriggerAtOrBefore(rule, now));
        assertThat(instant(run.get("period_start"))).isEqualTo(expected.start());
        assertThat(instant(run.get("period_end"))).isEqualTo(expected.end());
        assertThat(run.get("period_label")).isEqualTo(expected.label());
        assertThat(run.get("state")).isEqualTo("PENDING");
        assertThat(run.get("tenant_id")).isEqualTo(tenant);
        assertThat(nextRunAt(schedule)).isEqualTo(ReportCalendar.nextTriggerAfter(rule, now));
        assertThat(jdbc.queryForObject("select enabled from report_schedule where id = ?", Boolean.class, schedule))
                .isTrue();

        // 已推到下一次触发：再扫一轮不新增
        scheduler.enqueueDue();
        assertThat(scheduledRuns(schedule)).hasSize(1);
    }

    @Test
    void notDueNotEnqueued() {
        long tenant = createTenant("rs");
        long schedule = insertDaily(tenant, "未到期", sendTime(), "1 hour", null);
        scheduler.enqueueDue();
        assertThat(scheduledRuns(schedule)).isEmpty();
    }

    @Test
    void twoSchedulersExactlyOnce() throws Exception {
        long tenant = createTenant("rs");
        LocalTime at = sendTime();
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(insertDaily(tenant, "并发" + i, at, "-1 minute", null));
        }
        ReportScheduler other = new ReportScheduler(systemMapper, props, json, txManager, clock, generationWorker,
                sendWorker);
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        AtomicBoolean done = new AtomicBoolean();
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (ReportScheduler s : List.of(scheduler, other)) {
            threads.add(new Thread(() -> {
                try {
                    start.await();
                    for (int round = 0; round < 50; round++) {
                        s.enqueueDue();
                    }
                } catch (Throwable t) {
                    errors.add(t);
                }
            }));
        }
        Thread rewinder = new Thread(() -> {
            try {
                start.await();
                while (!done.get()) {
                    // 反复把 next_run_at 拨回过去：同一周期会被再次处理，唯一索引保证只入一条
                    jdbc.update("update report_schedule set next_run_at = now() - interval '1 minute' "
                            + "where tenant_id = ?", tenant);
                    Thread.sleep(5);
                }
            } catch (Throwable t) {
                errors.add(t);
            }
        });
        threads.forEach(Thread::start);
        rewinder.start();
        start.countDown();
        for (Thread t : threads) {
            t.join(120_000);
        }
        done.set(true);
        rewinder.join(10_000);

        assertThat(errors).isEmpty();
        for (long id : ids) {
            List<Map<String, Object>> runs = scheduledRuns(id);
            assertThat(runs).as("schedule %d", id).hasSize(1);
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from (select schedule_id, period_start from report_run
                 where tenant_id = ? and trigger = 'SCHEDULED' group by 1, 2 having count(*) > 1) d
                """, Long.class, tenant)).isZero();
    }

    @Test
    void tenantDisabledOnlyAdvances() {
        long tenant = createTenant("rs");
        LocalTime at = sendTime();
        long schedule = insertDaily(tenant, "停用租户", at, "-1 minute", null);
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", tenant);
        Instant now = dbNow();

        scheduler.enqueueDue();

        assertThat(scheduledRuns(schedule)).isEmpty();
        assertThat(nextRunAt(schedule))
                .isEqualTo(ReportCalendar.nextTriggerAfter(new Rule(ReportFrequency.DAILY, null, at, SHANGHAI), now));
        assertThat(jdbc.queryForObject("select enabled from report_schedule where id = ?", Boolean.class, schedule))
                .isTrue();
        assertThat(jdbc.queryForObject("select disabled_reason from report_schedule where id = ?", String.class,
                schedule)).isNull();
    }

    @Test
    void missedPeriodsOnlyLatest() {
        long tenant = createTenant("rs");
        LocalTime at = sendTime();
        long schedule = insertDaily(tenant, "停机三天", at, "-3 days", null);
        Rule rule = new Rule(ReportFrequency.DAILY, null, at, SHANGHAI);
        Instant now = dbNow();

        scheduler.enqueueDue();

        List<Map<String, Object>> runs = scheduledRuns(schedule);
        assertThat(runs).hasSize(1);
        Period latest = ReportCalendar.periodFor(rule, ReportCalendar.lastTriggerAtOrBefore(rule, now));
        assertThat(runs.get(0).get("period_label")).isEqualTo(latest.label());
        assertThat(latest.label()).isEqualTo(
                ReportCalendar.lastTriggerAtOrBefore(rule, now).atZone(SHANGHAI).toLocalDate().minusDays(1)
                        .toString());
        assertThat(nextRunAt(schedule)).isAfter(now);
    }

    @Test
    void definitionSnapshot() throws Exception {
        long tenant = createTenant("rs");
        long site = siteId(tenant);
        long siteSchedule = insertDaily(tenant, "站点日报", sendTime(), "-1 minute", site);
        long tenantSchedule = insertDaily(tenant, "全租户日报", sendTime(), "-1 minute", null);

        scheduler.enqueueDue();

        JsonNode def = json.readTree(jdbc.queryForObject(
                "select definition::text from report_run where schedule_id = ?", String.class, siteSchedule));
        assertThat(def.path("name").asText()).isEqualTo("站点日报");
        assertThat(def.path("type").asText()).isEqualTo("ALARM_SUMMARY");
        assertThat(def.path("params")).isEqualTo(json.readTree("{\"severities\":[\"CRITICAL\"]}"));
        assertThat(def.path("timezone").asText()).isEqualTo("Asia/Shanghai");
        assertThat(def.path("frequency").asText()).isEqualTo("DAILY");
        JsonNode scope = def.path("scope");
        assertThat(scope.path("type").asText()).isEqualTo("SITE");
        assertThat(scope.path("id").asLong()).isEqualTo(site);
        assertThat(scope.path("code").asText()).isEqualTo("default");
        assertThat(scope.path("name").asText()).isEqualTo("默认站点");
        ReportDefinition back = ReportDefinition.fromJson(json, def);
        assertThat(back.scope()).isEqualTo(new ReportDefinition.ScopeSnapshot("SITE", site, "default", "默认站点"));

        JsonNode tenantDef = json.readTree(jdbc.queryForObject(
                "select definition::text from report_run where schedule_id = ?", String.class, tenantSchedule));
        assertThat(ReportDefinition.fromJson(json, tenantDef).scope())
                .isEqualTo(ReportDefinition.ScopeSnapshot.tenant());

        long project = jdbc.queryForObject("select id from project where tenant_id = ? and is_default", Long.class,
                tenant);
        long projectSchedule = insertDaily(tenant, "项目日报", sendTime(), "-1 minute", null);
        jdbc.update("update report_schedule set scope_project_id = ? where id = ?", project, projectSchedule);
        scheduler.enqueueDue();
        JsonNode projectDef = json.readTree(jdbc.queryForObject(
                "select definition::text from report_run where schedule_id = ?", String.class, projectSchedule));
        assertThat(ReportDefinition.fromJson(json, projectDef).scope())
                .isEqualTo(new ReportDefinition.ScopeSnapshot("PROJECT", project, "default", "默认项目"));
    }

    /** 租户上下文的入队与系统 Mapper 同一条 SQL：插入成功返回 1，同一周期再插返回 0。 */
    @Test
    void tenantMapperInsertScheduledRun() {
        long tenant = createTenant("rs");
        long schedule = insertDaily(tenant, "补入队", sendTime(), "1 hour", null);
        ReportRun run = new ReportRun();
        run.setTenantId(tenant);
        run.setScheduleId(schedule);
        OffsetDateTime start = OffsetDateTime.of(2026, 12, 14, 16, 0, 0, 0, ZoneOffset.UTC);
        run.setPeriodStart(start);
        run.setPeriodEnd(start.plusDays(1));
        run.setPeriodLabel("2026-12-15");
        run.setDefinition(json.createObjectNode().put("name", "补入队"));
        int first = TenantContext.callAs(tenant, () -> runMapper.insertScheduledRun(run));
        int second = TenantContext.callAs(tenant, () -> runMapper.insertScheduledRun(run));
        assertThat(first).isEqualTo(1);
        assertThat(second).isZero();
        assertThat(scheduledRuns(schedule)).hasSize(1);
    }

    /** 改频率后新周期与旧运行同一起点（日报 12-07 → 周报 12-07~12-13）：唯一键含终点，新周期照常入队。 */
    @Test
    void frequencyChangeSameStartEnqueuesNewPeriod() {
        long tenant = createTenant("rs");
        LocalTime at = sendTime();
        long schedule = insertDaily(tenant, "改为周报", at, "1 hour", null);
        Rule weekly = new Rule(ReportFrequency.WEEKLY, 1, at, SHANGHAI);
        Period week = ReportCalendar.periodFor(weekly, ReportCalendar.lastTriggerAtOrBefore(weekly, dbNow()));
        // 旧的日报运行：起点与周报周期相同（周一），终点为次日
        Instant dayEnd = week.start().atZone(SHANGHAI).toLocalDate().plusDays(1).atStartOfDay(SHANGHAI).toInstant();
        jdbc.update("""
                insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label,
                    definition)
                values (?, ?, 'SCHEDULED', ?, ?, 'day', '{}')
                """, tenant, schedule, Timestamp.from(week.start()), Timestamp.from(dayEnd));
        jdbc.update("update report_schedule set frequency = 'WEEKLY', weekday = 1, "
                + "next_run_at = now() - interval '1 minute' where id = ?", schedule);

        scheduler.enqueueDue();

        List<Map<String, Object>> runs = scheduledRuns(schedule);
        assertThat(runs).hasSize(2);
        assertThat(runs).extracting(r -> instant(r.get("period_start"))).containsOnly(week.start());
        assertThat(runs).extracting(r -> instant(r.get("period_end"))).containsExactlyInAnyOrder(dayEnd, week.end());
        assertThat(runs).extracting(r -> r.get("period_label")).contains(week.label());
    }

    /** 规则无法解析的计划（时区被直接改坏）自动停用 INVALID_RULE，不入队、之后不再被锁定。 */
    @Test
    void invalidRuleAutoDisabled() {
        long tenant = createTenant("rs");
        long schedule = insertDaily(tenant, "坏时区", sendTime(), "-1 minute", null);
        jdbc.update("update report_schedule set timezone = 'Mars/Base' where id = ?", schedule);

        scheduler.enqueueDue();

        Map<String, Object> row = jdbc.queryForMap(
                "select enabled, next_run_at, disabled_reason, version from report_schedule where id = ?", schedule);
        assertThat(row.get("enabled")).isEqualTo(false);
        assertThat(row.get("next_run_at")).isNull();
        assertThat(row.get("disabled_reason")).isEqualTo("INVALID_RULE");
        assertThat(row.get("version")).isEqualTo(2);
        assertThat(scheduledRuns(schedule)).isEmpty();
    }

    /** 租户上下文入队：tenantId 与当前绑定的租户不同即拒绝，不插入。 */
    @Test
    void tenantMapperRejectsForeignTenant() {
        long tenant = createTenant("rs");
        long other = createTenant("rs");
        long schedule = insertDaily(tenant, "他租户", sendTime(), "1 hour", null);
        ReportRun run = new ReportRun();
        run.setTenantId(tenant);
        run.setScheduleId(schedule);
        OffsetDateTime start = OffsetDateTime.of(2026, 12, 14, 16, 0, 0, 0, ZoneOffset.UTC);
        run.setPeriodStart(start);
        run.setPeriodEnd(start.plusDays(1));
        run.setPeriodLabel("2026-12-15");
        run.setDefinition(json.createObjectNode());
        assertThatThrownBy(() -> TenantContext.callAs(other, () -> runMapper.insertScheduledRun(run)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(scheduledRuns(schedule)).isEmpty();
    }

    @Test
    void purgeExpired() {
        scheduler.purgeExpired();
        long tenant = createTenant("rs");
        long schedule = insertDaily(tenant, "保留期", sendTime(), "1 hour", null);
        long old = insertRunCreatedAgo(tenant, schedule, "91 days", 0);
        long recent = insertRunCreatedAgo(tenant, schedule, "89 days", 1);

        assertThat(scheduler.purgeExpired()).isEqualTo(1);

        assertThat(jdbc.queryForObject("select count(*) from report_run where id = ?", Long.class, old)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from report_run where id = ?", Long.class, recent))
                .isEqualTo(1);
    }

    private long insertRunCreatedAgo(long tenant, long schedule, String ago, int day) {
        OffsetDateTime start = OffsetDateTime.of(2026, 9, 1 + day, 0, 0, 0, 0, ZoneOffset.UTC);
        return jdbc.queryForObject("""
                insert into report_run (tenant_id, schedule_id, trigger, period_start, period_end, period_label,
                    definition, state, created_at)
                values (?, ?, 'SCHEDULED', ?, ?, 'x', '{}', 'SENT', now() - cast(? as interval)) returning id
                """, Long.class, tenant, schedule, start, start.plusDays(1), ago);
    }
}
