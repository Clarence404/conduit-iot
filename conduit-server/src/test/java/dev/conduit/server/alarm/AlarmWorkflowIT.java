package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.node.IntNode;
import dev.conduit.server.alarm.RuleParams.Comparator;
import dev.conduit.server.alarm.RuleParams.ThresholdParams;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 告警处理（V0.6-B spec 3.3～3.5）：手工关闭（活跃的记为手工恢复、未确认的补确认、写关闭人，不写发件箱）、重新打开（回到待确认）、
 * 手工关闭后规则处理器的恢复只写键行、评论边界（1000 码点、每条 500 条、已关闭可评论、他租户 404）、列表按指派人筛选。
 * shadow 授权模式（旧路径矩阵，租户管理员可写）；每个测试用独立租户。
 */
class AlarmWorkflowIT extends IntegrationTestBase {

    @Autowired
    AlarmWriter writer;
    @Autowired
    PlatformTransactionManager txManager;

    private long tenant;
    private String adminName;
    private String admin;
    private TestDevice device;
    private long deviceId;
    private long productId;
    private long ruleId;
    private long active;
    private long unacked;
    private long closed;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("aw-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        device = createDevice(tenant, "ENABLED");
        deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
        productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, device.productKey());
        ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '油温过高', 'THRESHOLD', 'CRITICAL',
                        '{"property":"oilTemp","op":"GT","value":90,"durationMinutes":3}'::jsonb) returning id
                """, Long.class, tenant, productId);
        active = alarm("ACTIVE", "now() - interval '3 minutes'", null, null);
        unacked = alarm("RECOVERED", "now() - interval '2 hours'", "now() - interval '1 hour'", null);
        closed = alarm("RECOVERED", "now() - interval '5 hours'", "now() - interval '4 hours'",
                "now() - interval '3 hours'");
    }

    /** 直接写一条告警；ackedAt 非空时同时写 closed_at = ackedAt。 */
    private long alarm(String status, String openedAt, String recoveredAt, String ackedAt) {
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, open_message, recovered_at, recover_reason, acked_at, acked_by_name, closed_at)
                values (?, ?, '油温过高', 'THRESHOLD', 'CRITICAL', ?, ?, ?, %s, '油温 92.3 ℃ > 90 ℃', %s, %s, %s, %s, %s)
                returning id
                """.formatted(openedAt, recoveredAt == null ? "null" : recoveredAt,
                        recoveredAt == null ? "null" : "'回落'", ackedAt == null ? "null" : ackedAt,
                        ackedAt == null ? "null" : "'someone'", ackedAt == null ? "null" : ackedAt),
                Long.class, tenant, ruleId, productId, deviceId, status);
    }

    private ResultActions postJson(String path, String body) throws Exception {
        return mvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, admin)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions close(String body) throws Exception {
        return postJson("/api/v1/alarms/close", body);
    }

    private ResultActions reopen(String body) throws Exception {
        return postJson("/api/v1/alarms/reopen", body);
    }

    private ResultActions comment(long id, String body) throws Exception {
        return postJson("/api/v1/alarms/" + id + "/comments", body);
    }

    private ResultActions list(String query) throws Exception {
        return mvc.perform(get("/api/v1/alarms" + query).header(HttpHeaders.AUTHORIZATION, admin));
    }

    private List<String> events(long alarmId) {
        return jdbc.queryForList("select kind from alarm_event where alarm_id = ? order by at, id", String.class, alarmId);
    }

    private int notificationRows() {
        return jdbc.queryForObject("select count(*) from alarm_notification where tenant_id = ?", Integer.class, tenant);
    }

    private static int i(long v) {
        return (int) v;
    }

    @Test
    void closeActiveAlarm() throws Exception {
        int before = notificationRows();
        close("{\"ids\":[%d],\"note\":\"现场确认传感器误报\"}".formatted(active)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(active))))
                .andExpect(jsonPath("$.unchanged").isEmpty())
                .andExpect(jsonPath("$.skipped").isEmpty());
        Map<String, Object> row = jdbc.queryForMap("select status, recover_reason, recovered_at, acked_at, ack_note, "
                + "acked_by_name, closed_at, closed_by_name from alarm where id = ?", active);
        assertThat(row.get("status")).isEqualTo("RECOVERED");
        assertThat(row.get("recover_reason")).isEqualTo("MANUAL");
        assertThat(row.get("recovered_at")).isNotNull();
        assertThat(row.get("acked_at")).isNotNull();
        assertThat(row.get("acked_by_name")).isEqualTo(adminName);
        assertThat(row.get("ack_note")).isEqualTo("现场确认传感器误报");
        assertThat(row.get("closed_at")).isNotNull();
        assertThat(row.get("closed_by_name")).isEqualTo(adminName);
        assertThat(events(active)).containsExactly("RECOVERED", "ACKNOWLEDGED", "CLOSED");
        assertThat(jdbc.queryForObject("select message from alarm_event where alarm_id = ? and kind = 'RECOVERED'",
                String.class, active)).isEqualTo("手工关闭");
        Map<String, Object> closedEvent = jdbc.queryForMap(
                "select actor_name, note from alarm_event where alarm_id = ? and kind = 'CLOSED'", active);
        assertThat(closedEvent.get("actor_name")).isEqualTo(adminName);
        assertThat(closedEvent.get("note")).isEqualTo("现场确认传感器误报");
        assertThat(notificationRows()).isEqualTo(before);
        // 视图：手工关闭的原因与关闭人
        list("?state=CLOSED").andExpect(jsonPath("$.items[0].id").value(i(active)))
                .andExpect(jsonPath("$.items[0].state").value("CLOSED"))
                .andExpect(jsonPath("$.items[0].recoverReason").value("MANUAL"))
                .andExpect(jsonPath("$.items[0].closedByName").value(adminName))
                .andExpect(jsonPath("$.items[0].assignee").doesNotExist());
    }

    @Test
    void closeUnackedRecovered() throws Exception {
        Object recoveredAt = jdbc.queryForObject("select recovered_at from alarm where id = ?", Object.class, unacked);
        close("{\"ids\":[%d],\"note\":\"已处理\"}".formatted(unacked)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(unacked))));
        Map<String, Object> row = jdbc.queryForMap(
                "select recovered_at, recover_reason, closed_at, closed_by_name from alarm where id = ?", unacked);
        assertThat(row.get("recovered_at")).isEqualTo(recoveredAt);
        assertThat(row.get("recover_reason")).isEqualTo("回落");
        assertThat(row.get("closed_at")).isNotNull();
        assertThat(row.get("closed_by_name")).isEqualTo(adminName);
        assertThat(events(unacked)).containsExactly("ACKNOWLEDGED", "CLOSED");
    }

    @Test
    void closeRequiresNote() throws Exception {
        close("{\"ids\":[%d]}".formatted(unacked)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        close("{\"ids\":[%d],\"note\":\"   \"}".formatted(unacked)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        close("{\"ids\":[%d],\"note\":\"%s\"}".formatted(unacked, "x".repeat(257))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        close("{\"ids\":[],\"note\":\"x\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        String ids = String.join(",", IntStream.rangeClosed(1, 101).mapToObj(String::valueOf).toList());
        close("{\"ids\":[" + ids + "],\"note\":\"x\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_IDS"));
        close("{\"ids\":[%d],\"note\":\"x\",\"force\":true}".formatted(unacked)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        reopen("{\"ids\":[%d]}".formatted(closed)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        reopen("{\"ids\":[%d],\"note\":\"x\",\"bogus\":1}".formatted(closed)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        assertThat(jdbc.queryForObject("select closed_at is null from alarm where id = ?", Boolean.class, unacked)).isTrue();
    }

    @Test
    void closeSkipsClosedAndOutOfScope() throws Exception {
        long other = createTenant("aw-");
        TestDevice od = createDevice(other, "ENABLED");
        long odId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, od.deviceKey());
        long opId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, od.productKey());
        long foreign = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                values (?, 'x', 'OFFLINE', 'MAJOR', ?, ?, 'ACTIVE', now()) returning id
                """, Long.class, other, opId, odId);
        close("{\"ids\":[%d,%d,%d,999999999],\"note\":\"批量关闭\"}".formatted(closed, unacked, foreign))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(unacked))))
                .andExpect(jsonPath("$.skipped[?(@.reason == 'CLOSED')].id", contains(i(closed))))
                .andExpect(jsonPath("$.skipped[?(@.reason == 'NOT_FOUND')].id",
                        containsInAnyOrder(i(foreign), 999999999)));
        assertThat(jdbc.queryForObject("select status from alarm where id = ?", String.class, foreign))
                .isEqualTo("ACTIVE");
        assertThat(events(closed)).isEmpty();
    }

    @Test
    void reopenReturnsToUnacked() throws Exception {
        close("{\"ids\":[%d],\"note\":\"关闭\"}".formatted(unacked)).andExpect(status().isOk());
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now() where id = ?", userId(adminName), unacked);
        reopen("{\"ids\":[%d,%d],\"note\":\"问题复现\"}".formatted(unacked, active)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(unacked))))
                .andExpect(jsonPath("$.unchanged").isEmpty())
                .andExpect(jsonPath("$.skipped[0].id").value(i(active)))
                .andExpect(jsonPath("$.skipped[0].reason").value("NOT_CLOSED"));
        Map<String, Object> row = jdbc.queryForMap("select status, acked_at, acked_by_name, ack_note, closed_at, "
                + "closed_by_name, assignee_user_id from alarm where id = ?", unacked);
        assertThat(row.get("status")).isEqualTo("RECOVERED");
        assertThat(row.get("acked_at")).isNull();
        assertThat(row.get("acked_by_name")).isNull();
        assertThat(row.get("ack_note")).isNull();
        assertThat(row.get("closed_at")).isNull();
        assertThat(row.get("closed_by_name")).isNull();
        assertThat(((Number) row.get("assignee_user_id")).longValue()).isEqualTo(userId(adminName));
        assertThat(events(unacked)).containsExactly("ACKNOWLEDGED", "CLOSED", "REOPENED");
        Map<String, Object> reopened = jdbc.queryForMap(
                "select actor_name, note from alarm_event where alarm_id = ? and kind = 'REOPENED'", unacked);
        assertThat(reopened.get("actor_name")).isEqualTo(adminName);
        assertThat(reopened.get("note")).isEqualTo("问题复现");
        list("?state=UNACKED").andExpect(jsonPath("$.items[*].id", contains(i(unacked))))
                .andExpect(jsonPath("$.items[0].state").value("UNACKED"))
                .andExpect(jsonPath("$.items[0].closedByName").doesNotExist())
                .andExpect(jsonPath("$.items[0].assignee.username").value(adminName))
                .andExpect(jsonPath("$.items[0].assignedAt").isNotEmpty());
        // 活跃告警未被改动
        assertThat(jdbc.queryForObject("select status from alarm where id = ?", String.class, active)).isEqualTo("ACTIVE");
    }

    @Test
    void processorRecoverAfterManualCloseWritesOnlyKey() throws Exception {
        close("{\"ids\":[%d],\"note\":\"手工处理\"}".formatted(active)).andExpect(status().isOk());
        Map<String, Object> before = jdbc.queryForMap("select * from alarm where id = ?", active);
        int eventsBefore = events(active).size();
        int notificationsBefore = notificationRows();
        int keysBefore = jdbc.queryForObject("select count(*) from alarm_effect_key where tenant_id = ?", Integer.class,
                tenant);
        AlarmRule rule = new AlarmRule(ruleId, tenant, productId, device.productKey(), null, null, "油温过高",
                RuleType.THRESHOLD, Severity.CRITICAL, true,
                new ThresholdParams("oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 0), List.of(), 1);
        long at = System.currentTimeMillis();
        String key = "alarm:" + ruleId + ":" + device.deviceKey() + ":RECOVERED:" + at;
        TransactionTemplate tx = new TransactionTemplate(txManager);
        TenantContext.runAs(tenant, () -> tx.executeWithoutResult(s ->
                writer.recover(key, rule, deviceId, at, "80", "回落")));
        assertThat(jdbc.queryForMap("select * from alarm where id = ?", active)).isEqualTo(before);
        assertThat(events(active)).hasSize(eventsBefore);
        assertThat(notificationRows()).isEqualTo(notificationsBefore);
        assertThat(jdbc.queryForObject("select count(*) from alarm_effect_key where tenant_id = ?", Integer.class,
                tenant)).isEqualTo(keysBefore + 1);
    }

    @Test
    void commentBounds() throws Exception {
        String max = "温".repeat(999) + "😀"; // 1000 个码点（含一个代理对）
        comment(unacked, "{\"text\":\"  " + max + "  \"}").andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("COMMENT"))
                .andExpect(jsonPath("$.actorName").value(adminName))
                .andExpect(jsonPath("$.note").value(max));
        comment(unacked, "{\"text\":\"" + max + "x\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        comment(unacked, "{\"text\":\"   \"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        comment(unacked, "{}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        comment(unacked, "{\"text\":\"x\",\"html\":true}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
        // 已关闭的告警也可评论（复盘）
        comment(closed, "{\"text\":\"复盘：传感器老化\"}").andExpect(status().isCreated());
        assertThat(events(closed)).containsExactly("COMMENT");
        // 第 501 条 409
        jdbc.update("""
                insert into alarm_event (tenant_id, alarm_id, kind, at, actor_name, note)
                select ?, ?, 'COMMENT', now(), 'x', 'c' || g from generate_series(1, 499) g
                """, tenant, unacked);
        assertThat(jdbc.queryForObject("select count(*) from alarm_event where alarm_id = ? and kind = 'COMMENT'",
                Integer.class, unacked)).isEqualTo(500);
        comment(unacked, "{\"text\":\"再来一条\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TOO_MANY_COMMENTS"));
        // 他租户告警 404
        long other = createTenant("aw-");
        TestDevice od = createDevice(other, "ENABLED");
        long odId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, od.deviceKey());
        long opId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, od.productKey());
        long foreign = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                values (?, 'x', 'OFFLINE', 'MAJOR', ?, ?, 'ACTIVE', now()) returning id
                """, Long.class, other, opId, odId);
        comment(foreign, "{\"text\":\"越权\"}").andExpect(status().isNotFound());
        comment(999999999, "{\"text\":\"不存在\"}").andExpect(status().isNotFound());
        // 详情时间线里能看到评论
        mvc.perform(get("/api/v1/alarms/{id}", closed).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(jsonPath("$.events[0].kind").value("COMMENT"))
                .andExpect(jsonPath("$.events[0].note").value("复盘：传感器老化"));
    }

    @Test
    void assigneeFilter() throws Exception {
        String otherUser = createUser(tenant, Roles.TENANT_ADMIN, false);
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now() where id = ?", userId(adminName), active);
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now() where id = ?", userId(otherUser), unacked);
        jdbc.update("update app_user set display_name = '值班员乙' where username = ?", otherUser);
        list("?state=ALL&assignee=me").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(i(active)))
                .andExpect(jsonPath("$.items[0].assignee.username").value(adminName));
        list("?state=ALL&assignee=none").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(i(closed)))
                .andExpect(jsonPath("$.items[0].assignee").doesNotExist());
        list("?state=ALL&assignee=" + otherUser).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(i(unacked)))
                .andExpect(jsonPath("$.items[0].assignee.displayName").value("值班员乙"));
        list("?state=ALL&assignee=no-such-user").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        // 他租户的同名查询不命中
        long other = createTenant("aw-");
        String foreignUser = createUser(other, Roles.TENANT_ADMIN, false);
        list("?state=ALL&assignee=" + foreignUser).andExpect(jsonPath("$.total").value(0));
        list("?state=ALL").andExpect(jsonPath("$.total").value(3));
    }
}
