package dev.conduit.server.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import dev.conduit.server.report.ReportTestSupport.MutableClock;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static dev.conduit.server.report.ReportTestSupport.content;
import static dev.conduit.server.report.ReportTestSupport.finished;
import static dev.conduit.server.report.ReportTestSupport.lines;
import static dev.conduit.server.report.ReportTestSupport.runUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * enforce 授权模式下的报表生成（V0.6-C spec 6.2）：负责人失去 report.manage 或类型的数据权限 → SKIPPED(OWNER_NO_ACCESS) 并停用计划；
 * 只读授权模式照常生成（负责人复核用不看 writable 的 {@link ScopeAccess#holds}）；取数按负责人的授权范围与计划范围。
 * <p>每个测试用独立租户：项目 P（站点 A1、A2），同一产品下设备 d1（A1）、d2（A2），各有一条周期内开启的告警。
 */
@SpringBootTest(properties = "conduit.authorization.mode=enforce")
class ReportGenerationEnforceIT extends IntegrationTestBase {

    private static final Instant START = Instant.parse("2026-12-14T16:00:00Z");

    @Autowired
    ReportGenerationWorker worker;
    @Autowired
    AuthorizationService authorization;
    @Autowired
    ObjectMapper json;
    @Autowired
    Clock systemClock;

    private long tenant;
    private String admin;
    private String project;
    private String a1;
    private long a1Id;
    private String d1;
    private String d2;

    @BeforeEach
    void setUp() throws Exception {
        worker.clock = new MutableClock();
        tenant = createTenant("rge-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        mvc.perform(get("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin)).andExpect(status().isOk());
        project = unique("p");
        long projectId = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, ?, '项目甲') "
                + "returning id", Long.class, tenant, project);
        a1 = unique("s");
        a1Id = site(projectId, a1, "甲一站");
        long a2Id = site(projectId, unique("s"), "甲二站");
        String productKey = unique("pk");
        long productId = jdbc.queryForObject("insert into product (tenant_id, product_key, name) values (?, ?, '变压器') "
                + "returning id", Long.class, tenant, productKey);
        d1 = device(productId, a1Id);
        d2 = device(productId, a2Id);
        alarm(productId, d1);
        alarm(productId, d2);
        customRole("CUSTOM_RPT_FULL", "[\"report.read\",\"report.manage\",\"alarm.read\",\"device.read\"]");
        customRole("CUSTOM_RPT_NOMANAGE", "[\"report.read\",\"alarm.read\"]");
        customRole("CUSTOM_RPT_NOALARM", "[\"report.read\",\"report.manage\"]");
    }

    @AfterEach
    void restore() {
        worker.clock = systemClock;
    }

    private long site(long projectId, String code, String name) {
        return jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, ?, ?) returning id",
                Long.class, tenant, projectId, code, name);
    }

    private String device(long productId, long siteId) {
        String key = unique("dk");
        jdbc.update("insert into device (tenant_id, product_id, site_id, device_key, name, secret_hash, secret_salt, status) "
                + "values (?, ?, ?, ?, ?, repeat('0', 64), repeat('0', 32), 'ENABLED')", tenant, productId, siteId, key,
                "设备" + key);
        return key;
    }

    private void alarm(long productId, String deviceKey) {
        jdbc.update("""
                insert into alarm (tenant_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                select ?, '油温过高', 'THRESHOLD', 'CRITICAL', ?, id, 'ACTIVE', ? from device where device_key = ?
                """, tenant, productId, Timestamp.from(START.plus(Duration.ofHours(2))), deviceKey);
    }

    private void customRole(String key, String permissions) throws Exception {
        mvc.perform(post("/api/v1/roles").header(HttpHeaders.AUTHORIZATION, admin).contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleKey\":\"%s\",\"name\":\"报表生成 %s\",\"scopeMask\":\"TENANT,PROJECT,SITE\",\"permissions\":%s}"
                        .formatted(key, key, permissions))).andExpect(status().is2xxSuccessful());
    }

    private void bind(String username, String bindingsJson) throws Exception {
        mvc.perform(put("/api/v1/users/{u}/bindings", username).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(bindingsJson)).andExpect(status().isOk());
    }

    private static String tenantBinding(String role) {
        return "[{\"roleKey\":\"%s\",\"scopeType\":\"TENANT\"}]".formatted(role);
    }

    /** 新建只有给定租户级角色的负责人，返回用户名。 */
    private String owner(String role) throws Exception {
        String username = createUser(tenant, Roles.TENANT_VIEWER, false);
        bind(username, tenantBinding(role));
        return username;
    }

    private long run(long schedule, ScopeSnapshot scope, Instant start) throws Exception {
        ReportDefinition def = new ReportDefinition("告警日报", ReportType.ALARM_SUMMARY, json.readTree("{}"), scope,
                "Asia/Shanghai", ReportFrequency.DAILY);
        return ReportTestSupport.run(jdbc, json, tenant, schedule, def, start, start.plus(Duration.ofDays(1)),
                "2026-12-15", Instant.parse("2000-01-01T00:00:00Z"), 0);
    }

    private Map<String, Object> scheduleRow(long id) {
        return jdbc.queryForMap("select enabled, disabled_reason from report_schedule where id = ?", id);
    }

    /** 先能生成；之后负责人改绑为没有 report.manage 的角色 → SKIPPED(OWNER_NO_ACCESS)，计划停用。 */
    @Test
    void revokeReportManage() throws Exception {
        assertRevoked("CUSTOM_RPT_NOMANAGE");
    }

    /** 负责人改绑为没有 alarm.read（类型的数据权限）的角色 → SKIPPED(OWNER_NO_ACCESS)，计划停用。 */
    @Test
    void revokeDataPermission() throws Exception {
        assertRevoked("CUSTOM_RPT_NOALARM");
    }

    private void assertRevoked(String weakerRole) throws Exception {
        String user = owner("CUSTOM_RPT_FULL");
        long s = ReportTestSupport.schedule(jdbc, tenant, unique("告警日报"), ReportType.ALARM_SUMMARY, "{}", null, null,
                userId(user), false);
        long ok = run(s, ScopeSnapshot.tenant(), START);
        assertThat(runUntil(worker, jdbc, ok, finished()).get("state")).isEqualTo("READY");

        bind(user, tenantBinding(weakerRole));
        long r = run(s, ScopeSnapshot.tenant(), START.minus(Duration.ofDays(1)));
        Map<String, Object> row = runUntil(worker, jdbc, r, finished());

        assertThat(row.get("state")).isEqualTo("SKIPPED");
        assertThat(row.get("reason")).isEqualTo("OWNER_NO_ACCESS");
        assertThat(scheduleRow(s).get("enabled")).isEqualTo(false);
        assertThat(scheduleRow(s).get("disabled_reason")).isEqualTo("OWNER_NO_ACCESS");
    }

    /**
     * 只读授权模式：负责人快照不可写，{@code ScopeAccess.allows(report.manage)} 为 false（对照），但报表照常生成——
     * 复核用 {@code holds}，否则切到只读会把全部计划自动停用。授权模式在启动时确定，这里临时改掉服务的模式字段。
     */
    @Test
    void readOnlyModeStillGenerates() throws Exception {
        String user = owner("CUSTOM_RPT_FULL");
        long ownerId = userId(user);
        long s = ReportTestSupport.schedule(jdbc, tenant, unique("告警日报"), ReportType.ALARM_SUMMARY, "{}", null, null,
                ownerId, false);
        long r = run(s, ScopeSnapshot.tenant(), START);
        AuthorizationService target = AopTestUtils.getUltimateTargetObject(authorization);
        ReflectionTestUtils.setField(target, "mode", "read-only");
        try {
            AuthorizedScope snapshot = TenantContext.callAs(tenant,
                    () -> authorization.resolve(new AuthPrincipal(ownerId, tenant, user, Roles.TENANT_VIEWER)));
            assertThat(snapshot.writable()).isFalse();
            assertThat(ScopeAccess.allows(snapshot, ReportAccess.MANAGE, null, null)).isFalse();
            assertThat(ScopeAccess.holds(snapshot, ReportAccess.MANAGE, null, null)).isTrue();

            Map<String, Object> row = runUntil(worker, jdbc, r, finished());

            assertThat(row.get("state")).isEqualTo("READY");
            assertThat(row.get("row_count")).isEqualTo(2);
            assertThat(scheduleRow(s).get("enabled")).isEqualTo(true);
        } finally {
            ReflectionTestUtils.setField(target, "mode", "enforce");
        }
    }

    /** 站点级负责人的站点报表：只含该站点设备的告警。 */
    @Test
    void siteOwnerSeesOnlySiteData() throws Exception {
        String user = createUser(tenant, Roles.TENANT_VIEWER, false);
        bind(user, "[{\"roleKey\":\"CUSTOM_RPT_FULL\",\"scopeType\":\"SITE\",\"projectCode\":\"%s\",\"siteCode\":\"%s\"}]"
                .formatted(project, a1));
        long s = ReportTestSupport.schedule(jdbc, tenant, unique("站点告警"), ReportType.ALARM_SUMMARY, "{}", null, a1Id,
                userId(user), false);
        long r = run(s, new ScopeSnapshot(ReportDefinition.SCOPE_SITE, a1Id, a1, "甲一站"), START);

        Map<String, Object> row = runUntil(worker, jdbc, r, finished());

        assertThat(row.get("state")).isEqualTo("READY");
        assertThat(row.get("row_count")).isEqualTo(1);
        List<String> lines = lines(content(jdbc, r));
        assertThat(lines).hasSize(2);
        assertThat(lines.get(1)).contains(d1).doesNotContain(d2);
    }
}
