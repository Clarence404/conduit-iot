package dev.conduit.server.alarm;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 告警对账与保留期清理（V0.5-B spec 4.1、4.2）：规则已删除 / 已停用、设备已停用 / 已退役、设备已不在规则范围的活跃告警
 * 被记为已恢复（写 RECOVERED，已确认的同时关闭并写 CLOSED，不写通知）；每天删除已关闭超过保留期的告警与过期的键行，
 * 活跃与待确认的告警不删。每个测试用独立租户。
 */
class AlarmReconcilerIT extends IntegrationTestBase {

    @Autowired
    AlarmReconciler reconciler;

    private long tenant;
    private long productId;
    private TestDevice device;
    private long deviceId;
    private long ruleId;

    @BeforeEach
    void setUp() {
        tenant = createTenant("arc-");
        device = createDevice(tenant, "ENABLED");
        deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, device.deviceKey());
        productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class, device.productKey());
        ruleId = rule(productId, "null", "null");
    }

    private long rule(long product, String projectId, String siteId) {
        return jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, scope_project_id, scope_site_id, name, type, severity, params)
                values (?, ?, %s, %s, '离线', 'OFFLINE', 'MAJOR', '{"offlineMinutes":5}'::jsonb) returning id
                """.formatted(projectId, siteId), Long.class, tenant, product);
    }

    private long active(long rule, long device, boolean acked) {
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, acked_at, acked_by_name)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, 'ACTIVE', now() - interval '1 hour', %s, %s) returning id
                """.formatted(acked ? "now() - interval '10 minutes'" : "null", acked ? "'someone'" : "null"),
                Long.class, tenant, rule, productId, device);
    }

    private Map<String, Object> row(long alarm) {
        return jdbc.queryForMap("select status, recover_reason, recovered_at, closed_at from alarm where id = ?", alarm);
    }

    private List<String> events(long alarm) {
        return jdbc.queryForList("select kind from alarm_event where alarm_id = ? order by id", String.class, alarm);
    }

    private int notifications(long alarm) {
        return jdbc.queryForObject("select count(*) from alarm_notification where alarm_id = ?", Integer.class, alarm);
    }

    @Test
    void deletedRuleAlarmRecovered() {
        long a = active(ruleId, deviceId, false);
        jdbc.update("delete from alarm_rule where id = ?", ruleId);
        assertThat(reconciler.reconcile()).isGreaterThanOrEqualTo(1);
        assertThat(row(a)).containsEntry("status", "RECOVERED").containsEntry("recover_reason", "规则已删除");
        assertThat(row(a).get("recovered_at")).isNotNull();
        assertThat(row(a).get("closed_at")).isNull();
        assertThat(events(a)).containsExactly("RECOVERED");
    }

    @Test
    void disabledRuleAlarmRecovered() {
        long a = active(ruleId, deviceId, false);
        jdbc.update("update alarm_rule set enabled = false where id = ?", ruleId);
        reconciler.reconcile();
        assertThat(row(a)).containsEntry("status", "RECOVERED").containsEntry("recover_reason", "规则已停用");
        assertThat(events(a)).containsExactly("RECOVERED");
    }

    @Test
    void acknowledgedActiveAlarmIsClosedWhenReconciled() {
        long a = active(ruleId, deviceId, true);
        jdbc.update("update alarm_rule set enabled = false where id = ?", ruleId);
        reconciler.reconcile();
        assertThat(row(a)).containsEntry("status", "RECOVERED");
        assertThat(row(a).get("closed_at")).isNotNull();
        assertThat(events(a)).containsExactly("RECOVERED", "CLOSED");
    }

    @Test
    void retiredDeviceAlarmRecovered() {
        long a = active(ruleId, deviceId, false);
        jdbc.update("update device set status = 'RETIRED' where id = ?", deviceId);
        reconciler.reconcile();
        assertThat(row(a)).containsEntry("status", "RECOVERED").containsEntry("recover_reason", "设备已退役");
    }

    @Test
    void disabledDeviceAlarmRecovered() {
        long a = active(ruleId, deviceId, false);
        jdbc.update("update device set status = 'DISABLED' where id = ?", deviceId);
        reconciler.reconcile();
        assertThat(row(a)).containsEntry("status", "RECOVERED").containsEntry("recover_reason", "设备已停用");
    }

    @Test
    void healthyAlarmStaysActive() {
        long a = active(ruleId, deviceId, false);
        reconciler.reconcile();
        assertThat(row(a)).containsEntry("status", "ACTIVE");
        assertThat(row(a).get("recover_reason")).isNull();
        assertThat(events(a)).isEmpty();
    }

    @Test
    void reconcilerRecoversAlarmWhenDeviceLeavesScope() {
        long project = jdbc.queryForObject("insert into project (tenant_id, code, name) values (?, 'pj2', '项目二') returning id",
                Long.class, tenant);
        long otherSite = jdbc.queryForObject("insert into site (tenant_id, project_id, code, name) values (?, ?, 's2', '站点二') returning id",
                Long.class, tenant, project);
        long defaultSite = jdbc.queryForObject("select site_id from device where id = ?", Long.class, deviceId);
        long defaultProject = jdbc.queryForObject("select project_id from site where id = ?", Long.class, defaultSite);
        long siteRule = rule(productId, "null", String.valueOf(defaultSite));
        long projectRule = rule(productId, String.valueOf(defaultProject), "null");
        long outsideSiteRule = rule(productId, "null", String.valueOf(otherSite));
        long outsideProjectRule = rule(productId, String.valueOf(project), "null");
        long inSite = active(siteRule, deviceId, false);
        long inProject = active(projectRule, deviceId, false);
        long outSite = active(outsideSiteRule, deviceId, false);
        long outProject = active(outsideProjectRule, deviceId, false);
        // 规则产品与设备产品不同
        long otherProduct = jdbc.queryForObject("insert into product (tenant_id, product_key, name) values (?, ?, '另一产品') returning id",
                Long.class, tenant, unique("pk"));
        long outProduct = active(rule(otherProduct, "null", "null"), deviceId, false);

        reconciler.reconcile();

        assertThat(row(inSite)).containsEntry("status", "ACTIVE");
        assertThat(row(inProject)).containsEntry("status", "ACTIVE");
        for (long a : new long[]{outSite, outProject, outProduct}) {
            assertThat(row(a)).containsEntry("status", "RECOVERED").containsEntry("recover_reason", "设备已不在规则范围");
            assertThat(events(a)).containsExactly("RECOVERED");
        }
    }

    @Test
    void reconcileWritesNoNotification() {
        long a = active(ruleId, deviceId, false);
        jdbc.update("update alarm_rule set enabled = false where id = ?", ruleId);
        reconciler.reconcile();
        assertThat(row(a)).containsEntry("status", "RECOVERED");
        assertThat(notifications(a)).isZero();
    }

    @Test
    void reasonsApplyInOrder() {
        // 规则已停用与设备已退役同时成立：按规则已停用记
        long a = active(ruleId, deviceId, false);
        jdbc.update("update alarm_rule set enabled = false where id = ?", ruleId);
        jdbc.update("update device set status = 'RETIRED' where id = ?", deviceId);
        reconciler.reconcile();
        assertThat(row(a)).containsEntry("recover_reason", "规则已停用");
    }

    @Test
    void retentionDeletesOnlyClosedOldAlarms() {
        long oldClosed = closedAlarm("now() - interval '100 days'");
        long recentClosed = closedAlarm("now() - interval '1 day'");
        long oldUnacked = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, recovered_at)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, 'RECOVERED', now() - interval '200 days',
                        now() - interval '199 days') returning id
                """, Long.class, tenant, ruleId, productId, deviceId);
        long oldActive = jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status, opened_at)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, 'ACTIVE', now() - interval '200 days') returning id
                """, Long.class, tenant, ruleId, productId, deviceId);
        jdbc.update("insert into alarm_event (tenant_id, alarm_id, kind, at) values (?, ?, 'OPENED', now())", tenant, oldClosed);
        jdbc.update("insert into alarm_effect_key (effect_key, tenant_id, created_at) values (?, ?, now() - interval '100 days')",
                "old-" + oldClosed, tenant);
        jdbc.update("insert into alarm_effect_key (effect_key, tenant_id) values (?, ?)", "new-" + oldClosed, tenant);

        AlarmReconciler.Purged purged = reconciler.purge();

        assertThat(purged.alarms()).isGreaterThanOrEqualTo(1);
        assertThat(exists(oldClosed)).isFalse();
        assertThat(exists(recentClosed)).isTrue();
        assertThat(exists(oldUnacked)).isTrue();
        assertThat(exists(oldActive)).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from alarm_event where alarm_id = ?", Integer.class, oldClosed)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from alarm_effect_key where effect_key = ?", Integer.class,
                "old-" + oldClosed)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from alarm_effect_key where effect_key = ?", Integer.class,
                "new-" + oldClosed)).isEqualTo(1);
    }

    private long closedAlarm(String closedAt) {
        return jdbc.queryForObject("""
                insert into alarm (tenant_id, rule_id, rule_name, rule_type, severity, product_id, device_id, status,
                                   opened_at, recovered_at, acked_at, acked_by_name, closed_at)
                values (?, ?, '离线', 'OFFLINE', 'MAJOR', ?, ?, 'RECOVERED', %s - interval '1 hour', %s, %s, 'x', %s)
                returning id
                """.formatted(closedAt, closedAt, closedAt, closedAt), Long.class, tenant, ruleId, productId, deviceId);
    }

    private boolean exists(long alarm) {
        return jdbc.queryForObject("select count(*) from alarm where id = ?", Integer.class, alarm) == 1;
    }
}
