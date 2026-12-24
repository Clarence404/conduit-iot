package dev.conduit.server.alarm;

import dev.conduit.server.auth.Roles;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 告警查询与确认接口（shadow 授权模式，旧路径矩阵；V0.5-B spec 4、7、8）：默认列表含活跃与待确认、状态筛选、
 * 行级 canAck、确认已恢复的告警即关闭、重复确认不重复记事件、超过 100 个 id 400、只读用户不能确认、详情含时间线与通知记录。
 * 每个测试用独立租户。
 */
class AlarmApiIT extends IntegrationTestBase {

    private long tenant;
    private String admin;
    private String viewer;
    private TestDevice device;
    private long deviceId;
    private long productId;
    private long ruleId;
    private long active;
    private long unacked;
    private long closed;

    @BeforeEach
    void setUp() throws Exception {
        tenant = createTenant("al-");
        admin = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
        viewer = bearer(login(createUser(tenant, Roles.TENANT_VIEWER, false), TEST_PASSWORD));
        device = createDevice(tenant, "ENABLED");
        deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
        productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, device.productKey());
        ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '油温过高', 'THRESHOLD', 'CRITICAL',
                        '{"property":"oilTemp","op":"GT","value":90,"durationMinutes":3}'::jsonb) returning id
                """, Long.class, tenant, productId);
        active = alarm("CRITICAL", "ACTIVE", "now() - interval '3 minutes'", null, null);
        unacked = alarm("MAJOR", "RECOVERED", "now() - interval '2 hours'", "now() - interval '1 hour'", null);
        closed = alarm("MINOR", "RECOVERED", "now() - interval '5 hours'", "now() - interval '4 hours'",
                "now() - interval '3 hours'");
    }

    /** 直接写一条告警（规则名称等为快照）；ackedAt 非空时同时写 closed_at = ackedAt。 */
    private long alarm(String severity, String status, String openedAt, String recoveredAt, String ackedAt) {
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, open_message, recovered_at, acked_at, acked_by_name, closed_at)
                values (?, ?, '油温过高', 'THRESHOLD', ?, ?, ?, ?, %s, '油温 92.3 ℃ > 90 ℃', %s, %s, %s, %s) returning id
                """.formatted(openedAt, recoveredAt == null ? "null" : recoveredAt, ackedAt == null ? "null" : ackedAt,
                ackedAt == null ? "null" : "'someone'", ackedAt == null ? "null" : ackedAt),
                Long.class, tenant, ruleId, severity, productId, deviceId, status);
    }

    private ResultActions list(String token, String query) throws Exception {
        return mvc.perform(get("/api/v1/alarms" + query).header(HttpHeaders.AUTHORIZATION, token));
    }

    private ResultActions ack(String token, String body) throws Exception {
        return mvc.perform(post("/api/v1/alarms/ack").header(HttpHeaders.AUTHORIZATION, token)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static int i(long v) {
        return (int) v;
    }

    @Test
    void defaultListShowsActiveAndUnacked() throws Exception {
        list(admin, "").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[*].id", contains(i(active), i(unacked))))
                .andExpect(jsonPath("$.items[0].state").value("ACTIVE"))
                .andExpect(jsonPath("$.items[1].state").value("UNACKED"))
                .andExpect(jsonPath("$.items[0].deviceKey").value(device.deviceKey()))
                .andExpect(jsonPath("$.items[0].deviceName").value("test device"))
                .andExpect(jsonPath("$.items[0].siteName").value("默认站点"))
                .andExpect(jsonPath("$.items[0].canAck").value(true));
        list(admin, "?state=ACTIVE").andExpect(jsonPath("$.items[*].id", contains(i(active))));
        list(admin, "?state=UNACKED").andExpect(jsonPath("$.items[*].id", contains(i(unacked))));
        list(admin, "?state=CLOSED").andExpect(jsonPath("$.items[0].state").value("CLOSED"))
                .andExpect(jsonPath("$.items[*].id", contains(i(closed))));
        list(admin, "?state=ALL").andExpect(jsonPath("$.total").value(3));
        list(admin, "?state=ALL&severity=MAJOR").andExpect(jsonPath("$.items[*].id", contains(i(unacked))));
        list(admin, "?state=ALL&type=OFFLINE").andExpect(jsonPath("$.total").value(0));
        list(admin, "?state=ALL&productKey=" + device.productKey()).andExpect(jsonPath("$.total").value(3));
        list(admin, "?state=ALL&deviceKey=no-such-device").andExpect(jsonPath("$.total").value(0));
        list(admin, "?state=ALL&deviceKey=" + device.deviceKey()).andExpect(jsonPath("$.total").value(3));
        long hourAgo = System.currentTimeMillis() - 90 * 60_000;
        list(admin, "?state=ALL&from=" + hourAgo).andExpect(jsonPath("$.items[*].id", contains(i(active))));
        list(admin, "?state=BOGUS").andExpect(status().isBadRequest());
        list(admin, "?severity=BOGUS").andExpect(status().isBadRequest());
        // 只读用户可看，canAck 为 false
        list(viewer, "").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].canAck").value(false));
    }

    @Test
    void ackRecoveredAlarmClosesIt() throws Exception {
        ack(admin, "{\"ids\":[%d],\"note\":\"已现场处理\"}".formatted(unacked)).andExpect(status().isOk())
                .andExpect(jsonPath("$.acked", contains(i(unacked)))).andExpect(jsonPath("$.skipped").isEmpty())
                .andExpect(jsonPath("$.alreadyAcked").isEmpty());
        var row = jdbc.queryForMap("select acked_at, acked_by_name, ack_note, closed_at from alarm where id = ?", unacked);
        assertThat(row.get("acked_at")).isNotNull();
        assertThat(row.get("ack_note")).isEqualTo("已现场处理");
        assertThat(row.get("closed_at")).isNotNull();
        assertThat(events(unacked)).containsExactly("ACKNOWLEDGED", "CLOSED");
        list(admin, "?state=CLOSED").andExpect(jsonPath("$.total").value(2));

        // 重复确认不改字段、不重复记事件
        ack(admin, "{\"ids\":[%d]}".formatted(unacked)).andExpect(jsonPath("$.acked").isEmpty())
                .andExpect(jsonPath("$.alreadyAcked", contains(i(unacked))));
        assertThat(events(unacked)).containsExactly("ACKNOWLEDGED", "CLOSED");
    }

    @Test
    void ackActiveAlarmDoesNotCloseItUntilRecovered() throws Exception {
        ack(admin, "{\"ids\":[%d]}".formatted(active)).andExpect(jsonPath("$.acked", contains(i(active))));
        assertThat(jdbc.queryForObject("select closed_at is null and acked_at is not null and status = 'ACTIVE' "
                + "from alarm where id = ?", Boolean.class, active)).isTrue();
        assertThat(events(active)).containsExactly("ACKNOWLEDGED");
        // 仍是活跃，列表里状态为 ACTIVE
        list(admin, "?state=ACTIVE").andExpect(jsonPath("$.items[0].state").value("ACTIVE"));
    }

    @Test
    void viewerCannotAck() throws Exception {
        ack(viewer, "{\"ids\":[%d]}".formatted(unacked)).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("select acked_at is null from alarm where id = ?", Boolean.class, unacked)).isTrue();
    }

    @Test
    void hundredAndOneIdsRejected() throws Exception {
        String ids = String.join(",", IntStream.rangeClosed(1, 101).mapToObj(String::valueOf).toList());
        ack(admin, "{\"ids\":[" + ids + "]}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_IDS"));
        ack(admin, "{\"ids\":[]}").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        ack(admin, "{\"ids\":[%d],\"note\":\"%s\"}".formatted(unacked, "x".repeat(257))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        String hundred = String.join(",", IntStream.rangeClosed(1, 100).mapToObj(String::valueOf).toList());
        ack(admin, "{\"ids\":[" + hundred + "]}").andExpect(status().isOk());
    }

    @Test
    void unknownAndOtherTenantIdsAreSkipped() throws Exception {
        long other = createTenant("al-");
        TestDevice od = createDevice(other, "ENABLED");
        long odId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, od.deviceKey());
        long opId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, od.productKey());
        long foreign = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                values (?, 'x', 'OFFLINE', 'MAJOR', ?, ?, 'ACTIVE', now()) returning id
                """, Long.class, other, opId, odId);
        ack(admin, "{\"ids\":[%d,%d,999999999]}".formatted(unacked, foreign)).andExpect(status().isOk())
                .andExpect(jsonPath("$.acked", contains(i(unacked))))
                .andExpect(jsonPath("$.skipped", containsInAnyOrder(i(foreign), 999999999)));
        assertThat(jdbc.queryForObject("select acked_at is null from alarm where id = ?", Boolean.class, foreign)).isTrue();
        mvc.perform(get("/api/v1/alarms/{id}", foreign).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound());
    }

    @Test
    void detailShowsTimelineAndNotifications() throws Exception {
        jdbc.update("insert into alarm_event (tenant_id, alarm_id, kind, at, value, message) values (?, ?, 'OPENED', now(), '92.3', '油温 92.3 ℃ > 90 ℃')",
                tenant, unacked);
        jdbc.update("insert into alarm_event (tenant_id, alarm_id, kind, at, message) values (?, ?, 'RECOVERED', now() + interval '1 second', '回落')",
                tenant, unacked);
        jdbc.update("insert into alarm_notification (tenant_id, alarm_id, rule_id, device_id, event, status, attempts, last_error, sent_at) "
                + "values (?, ?, ?, ?, 'OPENED', 'FAILED', 8, '连接超时', null)", tenant, unacked, ruleId, deviceId);
        mvc.perform(get("/api/v1/alarms/{id}", unacked).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alarm.id").value(i(unacked)))
                .andExpect(jsonPath("$.alarm.state").value("UNACKED"))
                .andExpect(jsonPath("$.alarm.canAck").value(false))
                .andExpect(jsonPath("$.events[*].kind", contains("OPENED", "RECOVERED")))
                .andExpect(jsonPath("$.notifications[0].event").value("OPENED"))
                .andExpect(jsonPath("$.notifications[0].status").value("FAILED"))
                .andExpect(jsonPath("$.notifications[0].attempts").value(8))
                .andExpect(jsonPath("$.notifications[0].lastError").value("连接超时"))
                .andExpect(jsonPath("$.channelConfigured").isBoolean());
        mvc.perform(get("/api/v1/alarms/{id}", 999999999).header(HttpHeaders.AUTHORIZATION, viewer))
                .andExpect(status().isNotFound());
    }

    /** 告警不存在：中英文 detail，码相同（国际化 A）。 */
    @Test
    void alarmNotFoundEnglish() throws Exception {
        mvc.perform(get("/api/v1/alarms/{id}", 999999999).header(HttpHeaders.AUTHORIZATION, admin))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ALARM_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("告警不存在"));
        mvc.perform(get("/api/v1/alarms/{id}", 999999999).header(HttpHeaders.AUTHORIZATION, admin)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ALARM_NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("Alarm not found"));
    }

    /** 超过 100 个 id：中文与迁移前一致，英文带原始数字（国际化 A）。 */
    @Test
    void tooManyIdsEnglish() throws Exception {
        String ids = String.join(",", IntStream.rangeClosed(1, 101).mapToObj(String::valueOf).toList());
        ack(admin, "{\"ids\":[" + ids + "]}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("一次最多确认 100 条告警"));
        mvc.perform(post("/api/v1/alarms/ack").header(HttpHeaders.AUTHORIZATION, admin)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[" + ids + "]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("TOO_MANY_IDS"))
                .andExpect(jsonPath("$.detail").value("At most 100 alarms can be acknowledged at a time"));
    }

    private List<String> events(long alarmId) {
        return jdbc.queryForList("select kind from alarm_event where alarm_id = ? order by id", String.class, alarmId);
    }

    /** 已存的系统中文按请求语言显示；人写的备注不翻译，中文请求与库中一致。 */
    @Test
    void storedSystemTextFollowsRequestLanguage() throws Exception {
        jdbc.update("update alarm set open_message = '油温 92.3 ℃ > 90 ℃ 持续 3 分钟', recover_value = '无数据', "
                + "recover_reason = '设备已停用' where id = ?", unacked);
        jdbc.update("insert into alarm_event (tenant_id, alarm_id, kind, at, value, message, note) "
                + "values (?, ?, 'RECOVERED', now(), '无数据', '设备已停用', '设备已停用')", tenant, unacked);
        mvc.perform(get("/api/v1/alarms/" + unacked).header(HttpHeaders.AUTHORIZATION, admin)
                        .header(HttpHeaders.ACCEPT_LANGUAGE, "en")).andExpect(status().isOk())
                .andExpect(jsonPath("$.alarm.openMessage").value("油温 92.3 ℃ > 90 ℃ for 3 min"))
                .andExpect(jsonPath("$.alarm.recoverValue").value("No data"))
                .andExpect(jsonPath("$.alarm.recoverReason").value("Device disabled"));
        String body = mvc.perform(get("/api/v1/alarms/" + unacked).header(HttpHeaders.AUTHORIZATION, admin)
                .header(HttpHeaders.ACCEPT_LANGUAGE, "en")).andReturn().getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(body).contains("\"message\":\"Device disabled\"");
        list(admin, "?state=UNACKED").andExpect(jsonPath("$.items[0].openMessage").value("油温 92.3 ℃ > 90 ℃ 持续 3 分钟"))
                .andExpect(jsonPath("$.items[0].recoverReason").value("设备已停用"));
    }
}
