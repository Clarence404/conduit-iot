package dev.conduit.server.export;

import dev.conduit.server.web.TestErrorMessages;
import com.jayway.jsonpath.JsonPath;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.alarm.AlarmService;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 告警 CSV 导出（V0.6-B spec 4.3，shadow 授权模式）：列头、评论数与指派人、与列表同一筛选、行数上限与并发上限。
 * 上限注入为 2 行、并发 1，便于用少量数据覆盖边界。每个测试用独立租户。
 */
@TestPropertySource(properties = {"conduit.export.max-rows=2", "conduit.export.max-concurrent=1"})
class AlarmExportIT extends IntegrationTestBase {

    static final String HEADER = "告警ID,级别,状态,规则,规则类型,产品,设备Key,设备,站点,开启时刻,开启值,开启说明,恢复时刻,"
            + "恢复值,恢复原因,确认时刻,确认人,确认备注,关闭时刻,关闭人,指派人,评论数";

    @Autowired
    ExportGate gate;

    @Autowired
    AlarmExporter exporter;

    @Autowired
    AlarmService alarmService;

    private long tenant;
    private String admin;
    private String adminName;
    private String viewer;
    private TestDevice device;
    private long active;
    private long unacked;
    private long closed;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("ae-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        device = createDevice(tenant, "ENABLED");
        long deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
        long productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class,
                device.productKey());
        long ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '油温过高', 'THRESHOLD', 'CRITICAL',
                        '{"property":"oilTemp","op":"GT","value":90,"durationMinutes":3}'::jsonb) returning id
                """, Long.class, tenant, productId);
        active = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, open_value, open_message)
                values (?, ?, '油温过高', 'THRESHOLD', 'CRITICAL', ?, ?, 'ACTIVE', '2026-12-16T01:30:00Z', '-5',
                        '=油温 92.3 ℃ > 90 ℃') returning id
                """, Long.class, tenant, ruleId, productId, deviceId);
        unacked = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, open_value, recovered_at, recover_value, recover_reason)
                values (?, ?, '油温过高', 'THRESHOLD', 'MAJOR', ?, ?, 'RECOVERED', '2026-12-16T00:30:00Z', '91',
                        '2026-12-16T00:40:00Z', '80', 'MANUAL') returning id
                """, Long.class, tenant, ruleId, productId, deviceId);
        closed = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, recovered_at, acked_at, acked_by_name, ack_note, closed_at, closed_by_name)
                values (?, ?, '油温过高', 'THRESHOLD', 'MINOR', ?, ?, 'RECOVERED', '2026-12-15T00:30:00Z',
                        '2026-12-15T00:40:00Z', '2026-12-15T00:50:00Z', 'someone', '已处理', '2026-12-15T00:50:00Z',
                        'someone') returning id
                """, Long.class, tenant, ruleId, productId, deviceId);
        // 指派：活跃告警指派给有显示名的用户，待确认的指派给没有显示名的（回退用户名）
        String duty = createUser(tenant, Roles.TENANT_ADMIN, false);
        jdbc.update("update app_user set display_name = '值班员甲' where username = ?", duty);
        jdbc.update("update alarm set assignee_user_id = (select id from app_user where username = ?), "
                + "assigned_at = now() where id = ?", duty, active);
        jdbc.update("update alarm set assignee_user_id = (select id from app_user where username = ?), "
                + "assigned_at = now() where id = ?", adminName, unacked);
        // 评论：活跃告警 2 条，另有一条非评论事件不计
        for (String kind : List.of("COMMENT", "COMMENT", "NOTE")) {
            jdbc.update("insert into alarm_event (tenant_id, alarm_id, kind, at, actor_name, note) "
                    + "values (?, ?, ?, now(), 'x', 'y')", tenant, active, kind);
        }
    }

    private MockHttpServletResponse export(String token, String query) throws Exception {
        return mvc.perform(get("/api/v1/alarms/export" + query).header(HttpHeaders.AUTHORIZATION, token))
                .andReturn().getResponse();
    }

    private static List<String> lines(MockHttpServletResponse r) {
        byte[] body = r.getContentAsByteArray();
        assertThat(Arrays.copyOf(body, 3)).containsExactly(0xEF, 0xBB, 0xBF);
        String text = new String(body, 3, body.length - 3, StandardCharsets.UTF_8);
        assertThat(text).endsWith("\r\n");
        return List.of(text.split("\r\n"));
    }

    private long listTotal(String token, String query) throws Exception {
        String body = mvc.perform(get("/api/v1/alarms" + query).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return ((Number) JsonPath.read(body, "$.total")).longValue();
    }

    @Test
    void headerRowsCommentsAndAssignee() throws Exception {
        MockHttpServletResponse r = export(admin, "");
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getContentType()).startsWith("text/csv");
        assertThat(r.getHeader("Content-Disposition")).startsWith("attachment; filename*=UTF-8''%E5%91%8A%E8%AD%A6-");
        List<String> lines = lines(r);
        assertThat(lines.getFirst()).isEqualTo(HEADER);
        // 缺省状态（活跃与待确认）= 2 行，按开启时刻倒序
        assertThat(lines).hasSize(3);
        assertThat(lines.get(1)).isEqualTo(String.join(",", String.valueOf(active), "紧急", "活跃", "油温过高", "阈值持续",
                "test product", device.deviceKey(), "test device", "默认站点", "2026-12-16T09:30:00+08:00", "-5",
                "'=油温 92.3 ℃ > 90 ℃", "", "", "", "", "", "", "", "", "值班员甲", "2"));
        String[] second = lines.get(2).split(",", -1);
        assertThat(second[0]).isEqualTo(String.valueOf(unacked));
        assertThat(second[1]).isEqualTo("重要");
        assertThat(second[2]).isEqualTo("待确认");
        assertThat(second[12]).isEqualTo("2026-12-16T08:40:00+08:00");
        assertThat(second[14]).isEqualTo("手工关闭");
        // 没有显示名的指派人回退到用户名；没有评论为 0
        assertThat(second[20]).startsWith("u");
        assertThat(second[21]).isEqualTo("0");
    }

    @Test
    void timezoneParameterApplies() throws Exception {
        List<String> lines = lines(export(admin, "?state=ACTIVE&tz=UTC"));
        assertThat(lines.get(1).split(",", -1)[9]).isEqualTo("2026-12-16T01:30:00Z");
        MockHttpServletResponse bad = export(admin, "?tz=Mars/Base");
        assertThat(bad.getStatus()).isEqualTo(400);
        assertThat(JsonPath.<String>read(bad.getContentAsString(), "$.code")).isEqualTo("INVALID_TIMEZONE");
    }

    @Test
    void filtersMatchListAndViewerCanExport() throws Exception {
        for (String q : List.of("", "?state=ACTIVE", "?state=CLOSED", "?state=UNACKED&severity=MAJOR",
                "?state=ALL&severity=MINOR", "?assignee=none&state=ALL", "?deviceKey=no-such-device")) {
            assertThat(lines(export(viewer, q))).as(q).hasSize(1 + (int) listTotal(viewer, q));
        }
        List<String> closedRows = lines(export(admin, "?state=CLOSED"));
        String[] c = closedRows.get(1).split(",", -1);
        assertThat(c[0]).isEqualTo(String.valueOf(closed));
        assertThat(c[2]).isEqualTo("已关闭");
        assertThat(c[16]).isEqualTo("someone");
        assertThat(c[17]).isEqualTo("已处理");
        assertThat(c[18]).isEqualTo("2026-12-15T08:50:00+08:00");
        assertThat(c[19]).isEqualTo("someone");
    }

    @Test
    void overLimitIsRejectedWithTotalAndLimit() throws Exception {
        MockHttpServletResponse r = export(admin, "?state=ALL");
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(r.getContentType()).contains("json");
        String body = r.getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<String>read(body, "$.code")).isEqualTo("EXPORT_TOO_LARGE");
        assertThat(JsonPath.<Integer>read(body, "$.total")).isEqualTo(3);
        assertThat(JsonPath.<Integer>read(body, "$.limit")).isEqualTo(2);
    }

    @Test
    void secondConcurrentExportIsBusy() throws Exception {
        try (ExportGate.Permit held = gate.acquire()) {
            mvc.perform(get("/api/v1/alarms/export").header(HttpHeaders.AUTHORIZATION, admin))
                    .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("EXPORT_BUSY"));
        }
        // 释放后可以再导出
        assertThat(export(admin, "").getStatus()).isEqualTo(200);
    }

    /**
     * 键集分页：每页 1 条，第一页写出后把已写出的活跃告警关闭（移出缺省筛选）、并新开一条更新的告警。
     * 按 offset 翻页时第二页会跳过待确认告警；按游标翻页两条都在、且不含新开的那条。
     */
    @Test
    void rowsChangedBetweenPagesAreNotSkipped() throws Exception {
        exporter.chunkSize = 1;
        exporter.afterPage = page -> {
            if (page == 1) {
                jdbc.update("update alarm set status = 'RECOVERED', recovered_at = now(), acked_at = now(), "
                        + "acked_by_name = 'x', closed_at = now() where id = ?", active);
                jdbc.update("""
                        insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id,
                                           status, opened_at, recovered_at)
                        select tenant_id, rule_id, rule_name, rule_type, 'MINOR', product_id, device_id, 'RECOVERED',
                               '2026-12-16T02:00:00Z', '2026-12-16T02:01:00Z' from alarm where id = ?
                        """, unacked);
            }
        };
        try {
            List<String> lines = lines(export(admin, ""));
            assertThat(lines.subList(1, lines.size()).stream().map(l -> l.split(",")[0]).toList())
                    .containsExactly(String.valueOf(active), String.valueOf(unacked));
        } finally {
            exporter.chunkSize = AlarmExporter.CHUNK;
            exporter.afterPage = null;
        }
    }

    @Test
    void unknownStateIsBadRequestBeforeAnyByte() throws Exception {
        MockHttpServletResponse r = export(admin, "?state=BOGUS");
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(r.getContentType()).contains("json");
    }

    /**
     * 报表复用的写行层（V0.6-C spec 3.1、3.4）：级别集合 {CRITICAL, MAJOR} 不含 MINOR 行；listener 调用次数 = 返回行数 =
     * CSV 数据行数；行内容与 HTTP 导出同一 {@link AlarmExporter#row}。
     */
    @Test
    void writeRowsWithSeveritySet() throws Exception {
        long userId = jdbc.queryForObject("select id from app_user where username = ?", Long.class, adminName);
        AuthPrincipal actor = new AuthPrincipal(userId, tenant, adminName, Roles.TENANT_ADMIN);
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        StringWriter out = new StringWriter();
        List<AlarmView> seen = new ArrayList<>();
        long rows = TenantContext.callAs(tenant, () -> {
            AlarmService.AlarmQuery query = alarmService.prepare(actor, "ALL", Set.of(Severity.CRITICAL, Severity.MAJOR),
                    null, null, null, null, null, null, null);
            try {
                return exporter.writeRows(actor, query, zone, new CsvWriter(out), 10, seen::add, TestErrorMessages.zh());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });
        List<String> lines = List.of(out.toString().split("\r\n"));
        assertThat(lines.getFirst()).isEqualTo(HEADER);
        assertThat(rows).isEqualTo(2).isEqualTo(seen.size()).isEqualTo(lines.size() - 1);
        assertThat(lines.subList(1, lines.size()).stream().map(l -> l.split(",")[0]).toList())
                .containsExactly(String.valueOf(active), String.valueOf(unacked));
        assertThat(seen).extracting(AlarmView::severity).containsExactly("CRITICAL", "MAJOR");
        assertThat(lines.get(1)).isEqualTo(String.join(",",
                AlarmExporter.row(seen.getFirst(), 2, zone, TestErrorMessages.zh()).stream().map(CsvWriter::escape).toList()));

        // 空集合 = 全部级别；listener 可为 null
        StringWriter all = new StringWriter();
        long allRows = TenantContext.callAs(tenant, () -> {
            AlarmService.AlarmQuery query = alarmService.prepare(actor, "ALL", Set.of(), null, null, null, null, null,
                    null, null);
            try {
                return exporter.writeRows(actor, query, zone, new CsvWriter(all), 10, null, TestErrorMessages.zh());
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });
        assertThat(allRows).isEqualTo(3);
    }
}
