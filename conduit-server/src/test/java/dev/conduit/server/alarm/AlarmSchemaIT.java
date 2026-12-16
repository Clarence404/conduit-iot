package dev.conduit.server.alarm;

import dev.conduit.server.support.IntegrationTestBase;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V22 告警表结构（V0.5-B spec 4、6.3）：活跃告警唯一、级联与置空、效果键冲突返回 0、组合外键拒绝跨租户。 */
class AlarmSchemaIT extends IntegrationTestBase {

    @Autowired
    AlarmRuleMapper ruleMapper;

    /** 实体经 Mapper 往返：jsonb 参数与 text[] 邮箱列表（含空列表）按租户上下文读写。 */
    @Test
    void ruleEntityRoundTripsJsonbAndEmailArray() throws Exception {
        long tenant = createTenant("al");
        TestDevice d = createDevice(tenant, "ENABLED");
        AlarmRuleEntity r = new AlarmRuleEntity();
        r.setTenantId(tenant);
        r.setProductId(productId(d));
        r.setName("离线");
        r.setType("OFFLINE");
        r.setSeverity("WARNING");
        r.setEnabled(true);
        r.setParams(new ObjectMapper().readTree("{\"minutes\":5}"));
        r.setExtraEmails(java.util.List.of("a@example.com", "b@example.com"));
        r.setVersion(1L);
        TenantContext.set(tenant);
        ruleMapper.insert(r);
        AlarmRuleEntity back = ruleMapper.selectById(r.getId());
        assertThat(back.getParams().get("minutes").asInt()).isEqualTo(5);
        assertThat(back.getExtraEmails()).containsExactly("a@example.com", "b@example.com");
        back.setExtraEmails(java.util.List.of());
        ruleMapper.updateById(back);
        assertThat(ruleMapper.selectById(r.getId()).getExtraEmails()).isEmpty();
    }

    private long productId(TestDevice d) {
        return jdbc.queryForObject("select id from product where product_key = ?", Long.class, d.productKey());
    }

    private long deviceId(TestDevice d) {
        return jdbc.queryForObject("select id from device where device_key = ?", Long.class, d.deviceKey());
    }

    private long insertRule(long tenantId, long productId) {
        return jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '温度过高', 'THRESHOLD', 'CRITICAL', '{}'::jsonb) returning id
                """, Long.class, tenantId, productId);
    }

    private long insertAlarm(long tenantId, Long ruleId, long productId, long deviceId, String status) {
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                values (?, ?, '温度过高', 'THRESHOLD', 'CRITICAL', ?, ?, ?, now()) returning id
                """, Long.class, tenantId, ruleId, productId, deviceId, status);
    }

    @Test
    void secondActiveAlarmForSameRuleAndDeviceIsRejected() {
        long tenant = createTenant("al");
        TestDevice d = createDevice(tenant, "ENABLED");
        long rule = insertRule(tenant, productId(d));
        insertAlarm(tenant, rule, productId(d), deviceId(d), "ACTIVE");
        assertThatThrownBy(() -> insertAlarm(tenant, rule, productId(d), deviceId(d), "ACTIVE"))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 已恢复的不受限，可再开一条活跃
        insertAlarm(tenant, rule, productId(d), deviceId(d), "RECOVERED");
    }

    @Test
    void ruleDeleteKeepsAlarmWithNullRule() {
        long tenant = createTenant("al");
        TestDevice d = createDevice(tenant, "ENABLED");
        long rule = insertRule(tenant, productId(d));
        long alarm = insertAlarm(tenant, rule, productId(d), deviceId(d), "ACTIVE");
        jdbc.update("delete from alarm_rule where id = ?", rule);
        assertThat(jdbc.queryForObject("select count(*) from alarm where id = ? and rule_id is null", Integer.class, alarm))
                .isEqualTo(1);
    }

    @Test
    void deviceDeleteCascadesAlarmsEventsNotifications() {
        long tenant = createTenant("al");
        TestDevice d = createDevice(tenant, "ENABLED");
        long rule = insertRule(tenant, productId(d));
        long alarm = insertAlarm(tenant, rule, productId(d), deviceId(d), "ACTIVE");
        jdbc.update("insert into alarm_event (tenant_id, alarm_id, kind, at) values (?, ?, 'OPENED', now())", tenant, alarm);
        jdbc.update("""
                insert into alarm_notification (tenant_id, alarm_id, rule_id, device_id, event, status, next_attempt_at)
                values (?, ?, ?, ?, 'OPENED', 'PENDING', now())
                """, tenant, alarm, rule, deviceId(d));
        jdbc.update("delete from device where id = ?", deviceId(d));
        assertThat(jdbc.queryForObject("select count(*) from alarm where id = ?", Integer.class, alarm)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from alarm_event where alarm_id = ?", Integer.class, alarm)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from alarm_notification where alarm_id = ?", Integer.class, alarm)).isZero();
    }

    @Test
    void effectKeyInsertOnConflictReturnsZero() {
        long tenant = createTenant("al");
        String sql = "insert into alarm_effect_key (effect_key, tenant_id) values (?, ?) on conflict do nothing";
        assertThat(jdbc.update(sql, "alarm:1:dk:OPENED:1000", tenant)).isEqualTo(1);
        assertThat(jdbc.update(sql, "alarm:1:dk:OPENED:1000", tenant)).isZero();
    }

    @Test
    void crossTenantRuleDeviceIsRejected() {
        long t1 = createTenant("al");
        long t2 = createTenant("al");
        TestDevice d1 = createDevice(t1, "ENABLED");
        TestDevice d2 = createDevice(t2, "ENABLED");
        long rule1 = insertRule(t1, productId(d1));
        // 规则的产品属于别的租户
        assertThatThrownBy(() -> insertRule(t1, productId(d2))).isInstanceOf(DataIntegrityViolationException.class);
        // 告警的设备属于别的租户
        assertThatThrownBy(() -> insertAlarm(t1, rule1, productId(d1), deviceId(d2), "ACTIVE"))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 告警引用别的租户的规则
        assertThatThrownBy(() -> insertAlarm(t2, rule1, productId(d2), deviceId(d2), "ACTIVE"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    /** V28（V0.6-B spec 3.1）：告警指派与关闭人列、指派外键置空、事件新种类与 1000 字备注、发件箱 ASSIGNED 与其三列。 */
    @Test
    void v28Columns() {
        long tenant = createTenant("al");
        TestDevice d = createDevice(tenant, "ENABLED");
        long rule = insertRule(tenant, productId(d));
        long alarm = insertAlarm(tenant, rule, productId(d), deviceId(d), "RECOVERED");
        String user = createUser(tenant, "TENANT_ADMIN", false);
        long userId = userId(user);
        jdbc.update("update alarm set assignee_user_id = ?, assigned_at = now(), closed_by_name = ? where id = ?",
                userId, user, alarm);
        for (String kind : java.util.List.of("ASSIGNED", "UNASSIGNED", "COMMENT", "REOPENED")) {
            jdbc.update("insert into alarm_event (tenant_id, alarm_id, kind, at, note) values (?, ?, ?, now(), ?)",
                    tenant, alarm, kind, "评".repeat(1000));
        }
        assertThatThrownBy(() -> jdbc.update(
                "insert into alarm_event (tenant_id, alarm_id, kind, at) values (?, ?, 'BOGUS', now())", tenant, alarm))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("""
                insert into alarm_notification (tenant_id, alarm_id, rule_id, device_id, event, status, next_attempt_at,
                                                recipient_user_id, assigned_by_name, assign_note)
                values (?, ?, null, ?, 'ASSIGNED', 'PENDING', now(), ?, ?, '请处理')
                """, tenant, alarm, deviceId(d), userId, user);
        assertThat(jdbc.queryForObject("select count(*) from alarm_notification where alarm_id = ? and event = 'ASSIGNED'",
                Integer.class, alarm)).isEqualTo(1);
        // 用户删除时指派置空
        jdbc.update("delete from alarm_notification where alarm_id = ?", alarm);
        jdbc.update("delete from app_user where id = ?", userId);
        assertThat(jdbc.queryForObject("select assignee_user_id is null and closed_by_name = ? from alarm where id = ?",
                Boolean.class, user, alarm)).isTrue();
    }
}
