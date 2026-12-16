package dev.conduit.server.alarm;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 告警指派（V0.6-B spec 3.2、3.5、3.7）shadow 授权模式：指派写 ASSIGNED 事件与发件箱行（rule_id 为空、收件人固定），
 * 指派给自己 / 没有邮箱 / 关了告警邮件不写发件箱，取消指派写 UNASSIGNED，未变的进 unchanged，已关闭的跳过，
 * 他租户 / 停用 / 不存在的用户整次 400；只读用户不能指派、不能取候选人；候选人为本租户启用用户；我的待处理计数与列表一致。
 */
class AlarmAssignIT extends IntegrationTestBase {

    private long tenant;
    private String adminName;
    private String admin;
    private String duty;
    private long deviceId;
    private long productId;
    private long ruleId;
    private long active;
    private long unacked;
    private long closed;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("aa-");
        adminName = createUser(tenant, Roles.TENANT_ADMIN, false);
        admin = bearer(login(adminName, TEST_PASSWORD));
        duty = createUser(tenant, Roles.TENANT_VIEWER, false);
        jdbc.update("update app_user set email = 'duty@example.com', display_name = '值班员甲' where username = ?", duty);
        jdbc.update("update app_user set email = 'admin@example.com' where username = ?", adminName);
        TestDevice device = createDevice(tenant, "ENABLED");
        deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
        productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, device.productKey());
        ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', '{"offlineMinutes":5}'::jsonb) returning id
                """, Long.class, tenant, productId);
        active = alarm("ACTIVE", false);
        unacked = alarm("RECOVERED", false);
        closed = alarm("RECOVERED", true);
    }

    private long alarm(String status, boolean closedAlarm) {
        String recovered = "RECOVERED".equals(status) ? "now()" : "null";
        String closedAt = closedAlarm ? "now()" : "null";
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, recovered_at, acked_at, acked_by_name, closed_at)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, ?, now() - interval '1 hour', %s, %s, %s, %s) returning id
                """.formatted(recovered, closedAt, closedAlarm ? "'someone'" : "null", closedAt),
                Long.class, tenant, ruleId, productId, deviceId, status);
    }

    private ResultActions assign(String token, String body) throws Exception {
        return mvc.perform(post("/api/v1/alarms/assign").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions getAs(String token, String path) throws Exception {
        return mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, token));
    }

    private List<Map<String, Object>> outbox() {
        return jdbc.queryForList("select * from alarm_notification where tenant_id = ? order by id", tenant);
    }

    private List<Map<String, Object>> events(long alarmId) {
        return jdbc.queryForList("select kind, value, note, actor_name from alarm_event where alarm_id = ? order by id",
                alarmId);
    }

    private static int i(long v) {
        return (int) v;
    }

    @Test
    void assignWritesEventAndOutbox() throws Exception {
        assign(admin, "{\"ids\":[%d],\"assignee\":\"%s\",\"note\":\"请尽快到现场\"}".formatted(active, duty))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(active))))
                .andExpect(jsonPath("$.unchanged").isEmpty())
                .andExpect(jsonPath("$.skipped").isEmpty());
        Map<String, Object> row = jdbc.queryForMap("select assignee_user_id, assigned_at from alarm where id = ?", active);
        assertThat(((Number) row.get("assignee_user_id")).longValue()).isEqualTo(userId(duty));
        assertThat(row.get("assigned_at")).isNotNull();
        List<Map<String, Object>> ev = events(active);
        assertThat(ev).hasSize(1);
        assertThat(ev.getFirst()).containsEntry("kind", "ASSIGNED").containsEntry("value", duty)
                .containsEntry("note", "请尽快到现场").containsEntry("actor_name", adminName);
        List<Map<String, Object>> rows = outbox();
        assertThat(rows).hasSize(1);
        Map<String, Object> n = rows.getFirst();
        assertThat(n.get("event")).isEqualTo("ASSIGNED");
        assertThat(n.get("rule_id")).isNull();
        assertThat(n.get("status")).isEqualTo("PENDING");
        assertThat(((Number) n.get("alarm_id")).longValue()).isEqualTo(active);
        assertThat(((Number) n.get("device_id")).longValue()).isEqualTo(deviceId);
        assertThat(((Number) n.get("recipient_user_id")).longValue()).isEqualTo(userId(duty));
        assertThat(n.get("assigned_by_name")).isEqualTo(adminName);
        assertThat(n.get("assign_note")).isEqualTo("请尽快到现场");
        // 视图带指派人
        getAs(admin, "/api/v1/alarms/" + active).andExpect(status().isOk())
                .andExpect(jsonPath("$.alarm.assignee.username").value(duty))
                .andExpect(jsonPath("$.alarm.assignee.displayName").value("值班员甲"))
                .andExpect(jsonPath("$.events[0].kind").value("ASSIGNED"))
                .andExpect(jsonPath("$.notifications[0].event").value("ASSIGNED"));
    }

    @Test
    void selfAssignNoMail() throws Exception {
        assign(admin, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(active, adminName)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(active))));
        assertThat(events(active).getFirst()).containsEntry("kind", "ASSIGNED").containsEntry("value", adminName);
        // 没有邮箱、关了告警邮件的被指派人同样不写发件箱
        String noEmail = createUser(tenant, Roles.TENANT_VIEWER, false);
        assign(admin, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(unacked, noEmail)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(unacked))));
        jdbc.update("update app_user set alarm_email_enabled = false where username = ?", duty);
        assign(admin, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(active, duty)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(active))));
        assertThat(outbox()).isEmpty();
    }

    @Test
    void unassignWritesEvent() throws Exception {
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now() where id = ?", userId(duty), active);
        assign(admin, "{\"ids\":[%d],\"assignee\":null,\"note\":\"交回\"}".formatted(active)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(active))));
        Map<String, Object> row = jdbc.queryForMap("select assignee_user_id, assigned_at from alarm where id = ?", active);
        assertThat(row.get("assignee_user_id")).isNull();
        assertThat(row.get("assigned_at")).isNull();
        assertThat(events(active).getFirst()).containsEntry("kind", "UNASSIGNED").containsEntry("value", duty)
                .containsEntry("actor_name", adminName);
        assertThat(outbox()).isEmpty();
        // 再次取消：未变
        assign(admin, "{\"ids\":[%d]}".formatted(active)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").isEmpty()).andExpect(jsonPath("$.unchanged", contains(i(active))));
        assertThat(events(active)).hasSize(1);
    }

    @Test
    void sameAssigneeUnchanged() throws Exception {
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now() where id = ?", userId(duty), active);
        assign(admin, "{\"ids\":[%d,%d],\"assignee\":\"%s\"}".formatted(unacked, active, duty)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed", contains(i(unacked))))
                .andExpect(jsonPath("$.unchanged", contains(i(active))));
        assertThat(events(active)).isEmpty();
        assertThat(outbox()).hasSize(1);
    }

    @Test
    void closedSkipped() throws Exception {
        assign(admin, "{\"ids\":[999999999,%d],\"assignee\":\"%s\"}".formatted(closed, duty)).andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").isEmpty())
                .andExpect(jsonPath("$.skipped[0].id").value(i(closed)))
                .andExpect(jsonPath("$.skipped[0].reason").value("CLOSED"))
                .andExpect(jsonPath("$.skipped[1].id").value(999999999))
                .andExpect(jsonPath("$.skipped[1].reason").value("NOT_FOUND"));
        assertThat(jdbc.queryForObject("select assignee_user_id from alarm where id = ?", Long.class, closed)).isNull();
        assertThat(events(closed)).isEmpty();
    }

    @Test
    void assigneeOtherTenant400() throws Exception {
        long other = createTenant("aa-");
        String foreign = createUser(other, Roles.TENANT_ADMIN, false);
        assign(admin, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(active, foreign)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ASSIGNEE_NOT_FOUND"));
        assign(admin, "{\"ids\":[%d],\"assignee\":\"no-such-user\"}".formatted(active))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ASSIGNEE_NOT_FOUND"));
        assertThat(jdbc.queryForObject("select assignee_user_id from alarm where id = ?", Long.class, active)).isNull();
        assertThat(events(active)).isEmpty();
    }

    @Test
    void disabledAssignee400() throws Exception {
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", duty);
        assign(admin, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(active, duty)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("ASSIGNEE_NOT_FOUND"));
    }

    @Test
    void assignRequestValidation() throws Exception {
        String ids = LongStream.rangeClosed(1, 101).mapToObj(String::valueOf).collect(Collectors.joining(","));
        assign(admin, "{\"ids\":[" + ids + "],\"assignee\":null}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_IDS"));
        assign(admin, "{\"ids\":[],\"assignee\":null}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assign(admin, "{\"ids\":[%d],\"assignee\":\"%s\",\"note\":\"%s\"}".formatted(active, duty, "长".repeat(257)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assign(admin, "{\"ids\":[%d],\"assignee\":\"%s\",\"extra\":1}".formatted(active, duty))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UNKNOWN_FIELD"));
    }

    @Test
    void viewerCannotAssign403() throws Exception {
        String viewer = bearer(login(duty, TEST_PASSWORD));
        assign(viewer, "{\"ids\":[%d],\"assignee\":\"%s\"}".formatted(active, duty)).andExpect(status().isForbidden());
        assertThat(events(active)).isEmpty();
    }

    @Test
    void viewerCannotListCandidates403() throws Exception {
        String viewer = bearer(login(duty, TEST_PASSWORD));
        getAs(viewer, "/api/v1/alarms/" + active + "/assignees").andExpect(status().isForbidden());
        // 租户级候选人（筛选用）与我的待处理计数只读用户可用
        getAs(viewer, "/api/v1/alarms/assignees").andExpect(status().isOk());
        getAs(viewer, "/api/v1/alarms/mine/count").andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0));
    }

    @Test
    void candidatesForAlarmShadowAllEnabledUsers() throws Exception {
        String disabled = createUser(tenant, Roles.TENANT_VIEWER, false);
        jdbc.update("update app_user set status = 'DISABLED' where username = ?", disabled);
        String foreign = createUser(createTenant("aa-"), Roles.TENANT_ADMIN, false);
        List<String> expected = java.util.stream.Stream.of(adminName, duty).sorted().toList();
        getAs(admin, "/api/v1/alarms/" + active + "/assignees").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", contains(expected.toArray())))
                .andExpect(jsonPath("$[*].username", not(hasItem(disabled))))
                .andExpect(jsonPath("$[*].username", not(hasItem(foreign))));
        // keyword 匹配显示名或用户名（包含）
        getAs(admin, "/api/v1/alarms/" + active + "/assignees?keyword=值班").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", contains(duty)))
                .andExpect(jsonPath("$[0].displayName").value("值班员甲"));
        getAs(admin, "/api/v1/alarms/" + active + "/assignees?keyword=" + adminName.substring(2)).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", contains(adminName)));
        // LIKE 通配符按字面量匹配
        getAs(admin, "/api/v1/alarms/" + active + "/assignees?keyword=%25").andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        getAs(admin, "/api/v1/alarms/999999999/assignees").andExpect(status().isNotFound());
        // 租户级变体：shadow 下同为本租户全部启用用户
        getAs(admin, "/api/v1/alarms/assignees").andExpect(status().isOk())
                .andExpect(jsonPath("$[*].username", contains(expected.toArray())));
    }

    @Test
    void mineCountMatchesAssigneeMeList() throws Exception {
        long me = userId(adminName);
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now() where id in (?, ?, ?)", me, active,
                unacked, closed);
        long extra = alarm("RECOVERED", false);
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now() where id = ?", userId(duty), extra);
        getAs(admin, "/api/v1/alarms/mine/count").andExpect(status().isOk()).andExpect(jsonPath("$.count").value(2));
        getAs(admin, "/api/v1/alarms?state=OPEN_OR_UNACKED&assignee=me").andExpect(jsonPath("$.total").value(2));
    }
}
