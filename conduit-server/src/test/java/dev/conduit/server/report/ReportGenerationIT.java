package dev.conduit.server.report;

import dev.conduit.server.web.TestErrorMessages;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.alarm.AlarmService;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.export.AlarmExporter;
import dev.conduit.server.export.DeviceExporter;
import dev.conduit.server.export.ExportProperties;
import dev.conduit.server.export.ExportSupport;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.report.ReportTestSupport.MutableClock;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.io.StringWriter;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.conduit.server.report.ReportTestSupport.content;
import static dev.conduit.server.report.ReportTestSupport.finished;
import static dev.conduit.server.report.ReportTestSupport.instant;
import static dev.conduit.server.report.ReportTestSupport.lines;
import static dev.conduit.server.report.ReportTestSupport.runRow;
import static dev.conduit.server.report.ReportTestSupport.runUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;

/**
 * 报表生成（V0.6-C spec 3.1、3.2、5.3～5.5、6.2，shadow 授权模式）：手动调用 {@link ReportGenerationWorker#runOnce()}，
 * 时钟可前进。告警汇总与 V0.6-B 导出逐字节一致、设备状态快照、超限、失去租约、重试与退避、自动停用、代入负责人、半租约释放。
 * <p>周期固定为上海 2026-12-15（UTC 2026-12-14T16:00 ~ 2026-12-15T16:00）；每个测试用独立租户。
 */
class ReportGenerationIT extends IntegrationTestBase {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final Instant START = Instant.parse("2026-12-14T16:00:00Z");
    private static final Instant END = Instant.parse("2026-12-15T16:00:00Z");
    private static final String LABEL = "2026-12-15";

    @Autowired
    ReportGenerationWorker worker;
    @Autowired
    AlarmSummaryGenerator alarmGenerator;
    @Autowired
    DeviceStatusGenerator deviceGenerator;
    @Autowired
    ObjectMapper json;
    @Autowired
    Clock systemClock;
    @Autowired
    ReportProperties reportProps;
    @Autowired
    ExportProperties exportProps;
    @Autowired
    ReportRunMapper runMapper;
    @MockitoSpyBean
    AlarmService alarms;
    @MockitoSpyBean
    PresenceStore presence;

    private MutableClock clock;
    private long tenant;
    private String owner;
    private long ownerId;
    private TestDevice device;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        worker.clock = clock;
        tenant = createTenant("rg-");
        owner = createUser(tenant, Roles.TENANT_ADMIN, false);
        ownerId = userId(owner);
        device = createDevice(tenant, "ENABLED");
    }

    @AfterEach
    void restore() {
        worker.clock = systemClock;
        worker.afterGenerate = null;
        worker.beforeGenerate = null;
        worker.maxContentBytes = reportProps.maxContentBytes().toBytes();
        alarmGenerator.maxRows = exportProps.maxRows();
        deviceGenerator.maxRows = exportProps.maxRows();
    }

    private long deviceId(String key) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, key);
    }

    private long productId(String productKey) {
        return jdbc.queryForObject("select id from product where product_key = ?", Long.class, productKey);
    }

    private long alarm(String severity, String status, Instant openedAt, String extraSql) {
        long id = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                values (?, '油温过高', 'THRESHOLD', ?, ?, ?, ?, ?) returning id
                """, Long.class, tenant, severity, productId(device.productKey()), deviceId(device.deviceKey()), status,
                Timestamp.from(openedAt));
        if (extraSql != null) {
            jdbc.update("update alarm set " + extraSql + " where id = ?", id);
        }
        return id;
    }

    private long schedule(ReportType type, String params) {
        return ReportTestSupport.schedule(jdbc, tenant, unique("报表"), type, params, null, null, ownerId, false);
    }

    private long run(long schedule, ReportType type, String params, ScopeSnapshot scope) throws Exception {
        return run(schedule, type, params, scope, Instant.parse("2000-01-01T00:00:00Z"), 0);
    }

    private long run(long schedule, ReportType type, String params, ScopeSnapshot scope, Instant due, int attempts)
            throws Exception {
        return run(schedule, type, params, scope, due, attempts, START);
    }

    /** 周期从 start 起一天（同一计划的多条定时运行须周期不同）。 */
    private long run(long schedule, ReportType type, String params, ScopeSnapshot scope, Instant due, int attempts,
                     Instant start) throws Exception {
        ReportDefinition def = new ReportDefinition("日报", type, json.readTree(params), scope, "Asia/Shanghai",
                ReportFrequency.DAILY);
        return ReportTestSupport.run(jdbc, json, tenant, schedule, def, start, start.plus(Duration.ofDays(1)), LABEL,
                due, attempts);
    }

    private Map<String, Object> generate(long run) {
        return runUntil(worker, jdbc, run, finished().and(r -> !"PENDING".equals(r.get("state"))));
    }

    private Map<String, Object> scheduleRow(long id) {
        return jdbc.queryForMap("select enabled, disabled_reason, next_run_at from report_schedule where id = ?", id);
    }

    /** 告警汇总：表头与行与 V0.6-B 导出逐字节一致，只含周期内开启且级别在子集内的告警，状态为生成时刻。 */
    @Test
    void alarmSummaryMatchesExporter() throws Exception {
        alarm("CRITICAL", "ACTIVE", Instant.parse("2026-12-15T02:00:00Z"), null);
        alarm("MAJOR", "RECOVERED", Instant.parse("2026-12-15T03:00:00Z"),
                "recovered_at = '2026-12-15T03:10:00Z'");
        alarm("MINOR", "ACTIVE", Instant.parse("2026-12-15T04:00:00Z"), null);           // 级别不在子集
        alarm("CRITICAL", "ACTIVE", Instant.parse("2026-12-15T16:00:00Z"), null);        // 周期终点（不含）
        alarm("CRITICAL", "ACTIVE", Instant.parse("2026-12-14T15:59:59Z"), null);        // 周期前
        String params = "{\"severities\":[\"CRITICAL\",\"MAJOR\"]}";
        long s = schedule(ReportType.ALARM_SUMMARY, params);
        long r = run(s, ReportType.ALARM_SUMMARY, params, ScopeSnapshot.tenant());

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("reason")).isNull();
        assertThat(row.get("row_count")).isEqualTo(2);
        AuthPrincipal actor = new AuthPrincipal(ownerId, tenant, owner, Roles.TENANT_ADMIN);
        List<AlarmView> views = TenantContext.callAs(tenant, () -> alarms.page(actor,
                alarms.prepare(actor, "ALL", Set.of(Severity.CRITICAL, Severity.MAJOR), null, null, null,
                        START.toEpochMilli(), END.toEpochMilli(), null, null), null, 100));
        StringWriter expected = new StringWriter();
        ExportSupport.writeTo(expected, csv -> {
            csv.row(AlarmExporter.header(TestErrorMessages.zh()));
            for (AlarmView v : views) {
                csv.row(AlarmExporter.row(v, 0, SHANGHAI, TestErrorMessages.zh()));
            }
            return views.size();
        });
        assertThat(views).hasSize(2);
        String text = content(jdbc, r);
        assertThat(text).isEqualTo(expected.toString());
        assertThat(lines(text).get(1)).contains(",待确认,");   // 列表顺序：开启时刻倒序
        assertThat((String) row.get("summary")).startsWith("按级别：紧急 1 条，重要 1 条，次要 0 条\n"
                + "按状态：活跃 1 条，待确认 1 条，已关闭 0 条\n告警最多的设备：\n");
        assertThat(((Number) row.get("size_bytes")).longValue())
                .isEqualTo(text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertThat(row.get("generated_at")).isNotNull();
        assertThat(instant(row.get("next_attempt_at"))).isEqualTo(clock.instant());
    }

    /** 设备状态：范围内全部设备（含停用、退役），行数 = 设备数；摘要写明生成时刻快照。 */
    @Test
    void deviceStatusSnapshot() throws Exception {
        TestDevice disabled = createDevice(tenant, "DISABLED");
        TestDevice retired = createDevice(tenant, "RETIRED");
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("row_count")).isEqualTo(3);
        List<String> lines = lines(content(jdbc, r));
        assertThat(lines.get(0)).isEqualTo(String.join(",", DeviceExporter.header(TestErrorMessages.zh())));
        assertThat(lines).hasSize(4);
        assertThat(String.join("\n", lines)).contains(device.deviceKey(), disabled.deviceKey(), retired.deviceKey());
        assertThat((String) row.get("summary")).isEqualTo("""
                设备共 3 台：启用 1 台，停用 1 台，退役 1 台
                在线 0 台，离线 3 台
                以上为生成时刻快照，不是周期末的状态""");
    }

    /** Redis 不可用：在线两列为空、摘要写「在线状态暂不可用」，运行照常 READY。 */
    @Test
    void deviceStatusRedisDownStillReady() throws Exception {
        doAnswer(inv -> {
            if (Long.valueOf(tenant).equals(TenantContext.get())) {
                throw new RedisConnectionFailureException("redis down");
            }
            return inv.callRealMethod();
        }).when(presence).getAll(anyList());
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat((String) row.get("summary")).contains("在线状态暂不可用");
        List<String> lines = lines(content(jdbc, r));
        assertThat(lines).hasSize(2);
        // 第 6 列（在线）与第 13 列（最近上报）为空
        String[] cells = lines.get(1).split(",", -1);
        assertThat(cells[5]).isEmpty();
        assertThat(cells[12]).isEmpty();
    }

    /** 行数超过上限（注入 2）：READY + TOO_LARGE，不存内容，摘要写明行数。 */
    @Test
    void tooLargeByRows() throws Exception {
        alarmGenerator.maxRows = 2;
        for (int i = 0; i < 3; i++) {
            alarm("CRITICAL", "ACTIVE", Instant.parse("2026-12-15T02:00:00Z").plusSeconds(i), null);
        }
        long s = schedule(ReportType.ALARM_SUMMARY, "{}");
        long r = run(s, ReportType.ALARM_SUMMARY, "{}", ScopeSnapshot.tenant());

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("reason")).isEqualTo("TOO_LARGE");
        assertThat(row.get("no_content")).isEqualTo(true);
        assertThat(TenantContext.callAs(tenant, () -> runMapper.selectContent(r))).isNull();
        assertThat((String) row.get("summary")).contains("3 行").contains("上限 2 行");
    }

    /** 未压缩字节超过上限（注入 1 KiB）：写出途中中止，READY + TOO_LARGE，不存内容。 */
    @Test
    void tooLargeByBytes() throws Exception {
        worker.maxContentBytes = 1024;
        long siteId = jdbc.queryForObject("select id from site where tenant_id = ? and is_default", Long.class, tenant);
        for (int i = 0; i < 20; i++) {
            jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, "
                    + "status) values (?, ?, ?, ?, '一个名称比较长的演示设备', repeat('0', 64), repeat('0', 32), 'ENABLED')",
                    tenant, productId(device.productKey()), siteId, unique("big"));
        }
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("reason")).isEqualTo("TOO_LARGE");
        assertThat(row.get("no_content")).isEqualTo(true);
        assertThat((String) row.get("summary")).contains("MiB");
    }

    /** 生成期间租约被他人改掉：写回 0 行，丢弃结果，状态不被覆盖。 */
    @Test
    void leaseLostResultDiscarded() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());
        Instant other = clock.instant().plus(Duration.ofHours(3));
        worker.afterGenerate = claim -> {
            if (claim.id() == r) {
                jdbc.update("update report_run set next_attempt_at = ? where id = ?", Timestamp.from(other), r);
            }
        };

        Map<String, Object> row = runUntil(worker, jdbc, r,
                x -> instant(x.get("next_attempt_at")).equals(other));
        worker.runOnce();
        row = runRow(jdbc, r);

        assertThat(row.get("state")).isEqualTo("GENERATING");
        assertThat(row.get("no_content")).isEqualTo(true);
        assertThat(row.get("generated_at")).isNull();
        assertThat(instant(row.get("next_attempt_at"))).isEqualTo(other);
    }

    /** 生成抛 503：attempts 递增、退避 1 / 2 / 4 / 8 分钟后退回 PENDING，第 5 次 FAILED(GENERATION_ERROR)。 */
    @Test
    void retryThenGenerationError() throws Exception {
        failAlarmCount(ApiException.unavailable("TIMESERIES_UNAVAILABLE"));
        long s = schedule(ReportType.ALARM_SUMMARY, "{}");
        long r = run(s, ReportType.ALARM_SUMMARY, "{}", ScopeSnapshot.tenant());

        long[] backoffMinutes = {1, 2, 4, 8};
        for (int attempt = 1; attempt <= 4; attempt++) {
            int expected = attempt;
            Map<String, Object> row = runUntil(worker, jdbc, r, x -> ((Number) x.get("attempts")).intValue() == expected);
            assertThat(row.get("state")).isEqualTo("PENDING");
            assertThat(row.get("attempts")).isEqualTo(attempt);
            assertThat((String) row.get("last_error")).contains("ApiException");
            Instant next = instant(row.get("next_attempt_at"));
            assertThat(Duration.between(clock.instant(), next)).isEqualTo(Duration.ofMinutes(backoffMinutes[attempt - 1]));
            // 未到期时不重试
            worker.runOnce();
            assertThat(runRow(jdbc, r).get("attempts")).isEqualTo(attempt);
            clock.advance(Duration.ofMinutes(backoffMinutes[attempt - 1]));
        }
        Map<String, Object> row = runUntil(worker, jdbc, r, finished());
        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("GENERATION_ERROR");
        assertThat(row.get("attempts")).isEqualTo(5);
        assertThat(scheduleRow(s).get("enabled")).isEqualTo(true);
    }

    /** 400 / 500 不重试：直接 FAILED(QUERY_ERROR)。 */
    @Test
    void badRequestIsQueryError() throws Exception {
        failAlarmCount(ApiException.badRequest("INVALID_REQUEST"));
        long s = schedule(ReportType.ALARM_SUMMARY, "{}");
        long r = run(s, ReportType.ALARM_SUMMARY, "{}", ScopeSnapshot.tenant());

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("QUERY_ERROR");
        assertThat(row.get("attempts")).isEqualTo(0);
    }

    private void failAlarmCount(ApiException e) {
        doAnswer(inv -> {
            if (Long.valueOf(tenant).equals(TenantContext.get())) {
                throw e;
            }
            return inv.callRealMethod();
        }).when(alarms).count(any());
    }

    /** 之前失败过的运行生成成功后 attempts 清零（发送重新计 5 次）。 */
    @Test
    void successResetsAttempts() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant(), Instant.parse("2000-01-01T00:00:00Z"), 3);

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("attempts")).isEqualTo(0);
        assertThat(row.get("last_error")).isNull();
    }

    /** 站点编码被改：FAILED(SCOPE_NOT_FOUND)，计划自动停用。 */
    @Test
    void scopeCodeChanged() throws Exception {
        long projectId = jdbc.queryForObject("select id from project where tenant_id = ? and is_default", Long.class,
                tenant);
        String code = unique("s");
        long siteId = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '一号站') "
                + "returning id", Long.class, tenant, projectId, code);
        long s = ReportTestSupport.schedule(jdbc, tenant, unique("站点报表"), ReportType.DEVICE_STATUS, "{}", null, siteId,
                ownerId, false);
        long r = run(s, ReportType.DEVICE_STATUS, "{}", new ScopeSnapshot(ReportDefinition.SCOPE_SITE, siteId, code,
                "一号站"));
        jdbc.update("update site set code = ? where id = ?", unique("s"), siteId);

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("SCOPE_NOT_FOUND");
        Map<String, Object> sch = scheduleRow(s);
        assertThat(sch.get("enabled")).isEqualTo(false);
        assertThat(sch.get("disabled_reason")).isEqualTo("SCOPE_NOT_FOUND");
        assertThat(sch.get("next_run_at")).isNull();
    }

    /** 负责人已停用：SKIPPED(OWNER_DISABLED)，计划自动停用。 */
    @Test
    void ownerDisabled() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());
        jdbc.update("update app_user set status = 'DISABLED' where id = ?", ownerId);

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("SKIPPED");
        assertThat(row.get("reason")).isEqualTo("OWNER_DISABLED");
        assertThat(scheduleRow(s).get("enabled")).isEqualTo(false);
        assertThat(scheduleRow(s).get("disabled_reason")).isEqualTo("OWNER_DISABLED");
    }

    /**
     * 复核与写回之间负责人换了人（他人启用 / 编辑保存）：运行照常 SKIPPED(OWNER_DISABLED)，但自动停用按复核时的负责人
     * 条件更新，0 行即跳过，不撤销新负责人的启用（最终审查修复 Minor 1）。
     */
    @Test
    void autoDisableSkippedWhenOwnerChanged() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());
        jdbc.update("update app_user set status = 'DISABLED' where id = ?", ownerId);
        long other = userId(createUser(tenant, Roles.TENANT_ADMIN, false));
        worker.beforeGenerate = claim -> {
            if (claim.id() == r) {
                jdbc.update("update report_schedule set owner_user_id = ? where id = ?", other, s);
            }
        };

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("SKIPPED");
        assertThat(row.get("reason")).isEqualTo("OWNER_DISABLED");
        assertThat(scheduleRow(s).get("enabled")).isEqualTo(true);
        assertThat(scheduleRow(s).get("disabled_reason")).isNull();
    }

    /**
     * 崩溃循环（最终审查修复 Minor 4）：租约过期的 GENERATING 被重新认领时 attempts + 1；再计一次就到上限的直接
     * FAILED(GENERATION_ERROR)、计入这一次，不再认领（不进入生成）。
     */
    @Test
    void crashedGenerationCountsAndStopsAtLimit() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        Instant expired = Instant.parse("2000-01-01T00:00:00Z");
        long r1 = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant(), expired, 2, START);
        long r2 = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant(), expired,
                ReportFailures.MAX_ATTEMPTS - 1, START.minus(Duration.ofDays(1)));
        jdbc.update("update report_run set state = 'GENERATING' where id in (?, ?)", r1, r2);
        Set<Long> processed = ConcurrentHashMap.newKeySet();
        AtomicInteger attemptsSeen = new AtomicInteger(-1);
        worker.beforeGenerate = claim -> {
            processed.add(claim.id());
            if (claim.id() == r1) {
                attemptsSeen.set(jdbc.queryForObject("select attempts from report_run where id = ?", Integer.class, r1));
            }
        };

        Map<String, Object> first = runUntil(worker, jdbc, r1, finished());
        Map<String, Object> second = runRow(jdbc, r2);

        assertThat(attemptsSeen.get()).isEqualTo(3);
        assertThat(first.get("state")).isEqualTo("READY");
        assertThat(second.get("state")).isEqualTo("FAILED");
        assertThat(second.get("reason")).isEqualTo("GENERATION_ERROR");
        assertThat(second.get("attempts")).isEqualTo(ReportFailures.MAX_ATTEMPTS);
        assertThat((String) second.get("last_error")).contains("中断");
        assertThat(processed).doesNotContain(r2);
    }

    /** 租户已停用：SKIPPED(TENANT_DISABLED)，计划不停用。 */
    @Test
    void tenantDisabledSkipsButKeepsEnabled() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());
        jdbc.update("update tenant set status = 'DISABLED' where id = ?", tenant);

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("SKIPPED");
        assertThat(row.get("reason")).isEqualTo("TENANT_DISABLED");
        assertThat(scheduleRow(s).get("enabled")).isEqualTo(true);
        assertThat(scheduleRow(s).get("disabled_reason")).isNull();
    }

    /** shadow：负责人降为只读成员 → SKIPPED(OWNER_NO_ACCESS)，计划自动停用。 */
    @Test
    void shadowOwnerDemotedToViewer() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());
        jdbc.update("update app_user set role = ? where id = ?", Roles.TENANT_VIEWER, ownerId);

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("SKIPPED");
        assertThat(row.get("reason")).isEqualTo("OWNER_NO_ACCESS");
        assertThat(scheduleRow(s).get("disabled_reason")).isEqualTo("OWNER_NO_ACCESS");
    }

    /** 代入创建的计划：负责人为平台管理员，仍是平台管理员即照常生成（不依赖代入会话）。 */
    @Test
    void impersonatedOwnerStillRuns() throws Exception {
        long admin = userId(PLATFORM_ADMIN);
        long s = ReportTestSupport.schedule(jdbc, tenant, unique("代入报表"), ReportType.DEVICE_STATUS, "{}", null, null,
                admin, true);
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("row_count")).isEqualTo(1);
        assertThat(scheduleRow(s).get("enabled")).isEqualTo(true);
    }

    /** 本批用时超过租约一半（时钟在批中前进 6 分钟）：其余行释放（退回 PENDING、next_attempt_at = now、令牌条件，不计次数）。 */
    @Test
    void releaseAfterHalfLease() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r1 = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant(),
                Instant.parse("1999-01-01T00:00:00Z"), 0, START);
        long r2 = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant(),
                Instant.parse("1999-01-01T00:00:01Z"), 0, START.minus(Duration.ofDays(1)));
        long r3 = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant(),
                Instant.parse("1999-01-01T00:00:02Z"), 0, START.minus(Duration.ofDays(2)));
        AtomicBoolean advanced = new AtomicBoolean();
        worker.afterGenerate = claim -> {
            if (claim.id() == r1 && advanced.compareAndSet(false, true)) {
                clock.advance(Duration.ofMinutes(6));
            }
        };

        worker.runOnce();

        assertThat(runRow(jdbc, r1).get("state")).isEqualTo("READY");
        for (long r : new long[]{r2, r3}) {
            Map<String, Object> row = runRow(jdbc, r);
            assertThat(row.get("state")).isEqualTo("PENDING");
            assertThat(row.get("attempts")).isEqualTo(0);
            assertThat(instant(row.get("next_attempt_at"))).isEqualTo(clock.instant());
        }
        // 释放后立即可被重新认领
        worker.afterGenerate = null;
        assertThat(runUntil(worker, jdbc, r3, finished()).get("state")).isEqualTo("READY");
    }

    /** 生成前步骤抛确定性的运行时异常：每次认领计一次、退避，第 5 次 FAILED(GENERATION_ERROR)，last_error 有值。 */
    @Test
    void preGenerationExceptionRetriesThenFails() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());
        worker.beforeGenerate = claim -> {
            if (claim.id() == r) {
                throw new IllegalStateException("boom before generation");
            }
        };

        for (int attempt = 1; attempt <= 4; attempt++) {
            int expected = attempt;
            Map<String, Object> row = runUntil(worker, jdbc, r, x -> ((Number) x.get("attempts")).intValue() == expected);
            assertThat(row.get("state")).isEqualTo("PENDING");
            assertThat(row.get("attempts")).isEqualTo(attempt);
            clock.advance(ReportFailures.backoff(attempt));
        }
        Map<String, Object> row = runUntil(worker, jdbc, r, finished());

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("GENERATION_ERROR");
        assertThat(row.get("attempts")).isEqualTo(5);
        assertThat((String) row.get("last_error")).contains("IllegalStateException").contains("boom before generation");
    }

    /** 非致命 Error（StackOverflowError）：不让运行停在 GENERATING，直接 FAILED(GENERATION_ERROR)、计一次。 */
    @Test
    void stackOverflowFailsRun() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());
        worker.beforeGenerate = claim -> {
            if (claim.id() == r) {
                throw new StackOverflowError("deep");
            }
        };

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("GENERATION_ERROR");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).contains("StackOverflowError");
    }

    /** 快照参数读不出来（定义里多了未知字段）：与定义损坏一样 FAILED(GENERATION_ERROR)，不重试。 */
    @Test
    void corruptParamsIsGenerationError() throws Exception {
        long s = schedule(ReportType.ALARM_SUMMARY, "{}");
        long r = run(s, ReportType.ALARM_SUMMARY, "{\"bogus\":1}", ScopeSnapshot.tenant());

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("GENERATION_ERROR");
        assertThat(row.get("attempts")).isEqualTo(0);
        assertThat((String) row.get("last_error")).contains("CorruptSnapshotException");
    }

    /** 定义快照损坏（缺类型）：FAILED(GENERATION_ERROR)，不重试。 */
    @Test
    void corruptDefinitionIsGenerationError() throws Exception {
        long s = schedule(ReportType.DEVICE_STATUS, "{}");
        long r = run(s, ReportType.DEVICE_STATUS, "{}", ScopeSnapshot.tenant());
        jdbc.update("update report_run set definition = definition - 'type' where id = ?", r);

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("FAILED");
        assertThat(row.get("reason")).isEqualTo("GENERATION_ERROR");
        assertThat(row.get("attempts")).isEqualTo(0);
    }

    /** 项目范围的告警汇总：只含该项目下各站点设备的告警（其他项目的不含）。 */
    @Test
    void projectScopeAlarmSummary() throws Exception {
        String code = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目甲') "
                + "returning id", Long.class, tenant, code);
        long s1 = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '甲一站') "
                + "returning id", Long.class, tenant, projectId, unique("s"));
        long s2 = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, '甲二站') "
                + "returning id", Long.class, tenant, projectId, unique("s"));
        String inS1 = unique("dk");
        String inS2 = unique("dk");
        for (Object[] d : new Object[][]{{inS1, s1}, {inS2, s2}}) {
            jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, "
                    + "status) values (?, ?, ?, ?, '项目设备', repeat('0', 64), repeat('0', 32), 'ENABLED')",
                    tenant, productId(device.productKey()), d[1], d[0]);
        }
        for (String key : List.of(inS1, inS2, device.deviceKey())) {   // 最后一台在默认项目
            jdbc.update("""
                    insert into alarm (tenant_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                    values (?, '油温过高', 'THRESHOLD', 'CRITICAL', ?, ?, 'ACTIVE', ?)
                    """, tenant, productId(device.productKey()), deviceId(key),
                    Timestamp.from(Instant.parse("2026-12-15T02:00:00Z")));
        }
        long sch = ReportTestSupport.schedule(jdbc, tenant, unique("项目告警"), ReportType.ALARM_SUMMARY, "{}", projectId,
                null, ownerId, false);
        long r = run(sch, ReportType.ALARM_SUMMARY, "{}",
                new ScopeSnapshot(ReportDefinition.SCOPE_PROJECT, projectId, code, "项目甲"));

        Map<String, Object> row = generate(r);

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("row_count")).isEqualTo(2);
        String text = content(jdbc, r);
        assertThat(text).contains(inS1, inS2).doesNotContain(device.deviceKey());
    }
}
