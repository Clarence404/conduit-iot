package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.node.IntNode;
import dev.conduit.server.alarm.RuleParams.Comparator;
import dev.conduit.server.alarm.RuleParams.ThresholdParams;
import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.rules.runtime.FencedEffects;
import dev.conduit.server.rules.runtime.RuleRuntimeMetrics;
import dev.conduit.server.rules.runtime.SlotState;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import dev.conduit.server.rules.runtime.StreamLeaseMapper;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.tenant.TenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 告警写入（V0.5-B spec 4.3、5.1）：键行先写、重复键只生效一次；已有活跃告警时开启只记 NOTE；没有活跃告警时恢复只写键行；
 * 已确认的告警恢复即关闭；经带租约栅栏的 {@link FencedEffects} 写入时撞活跃唯一索引的路径不抛异常、键行随事务提交。
 */
class AlarmWriterIT extends IntegrationTestBase {

    private static final long T1 = 1_800_000_000_000L;

    @Autowired
    AlarmWriter writer;
    @Autowired
    AlarmEffects alarmEffects;
    @Autowired
    PlatformTransactionManager txManager;
    @Autowired
    StreamLeaseMapper leases;
    @Autowired
    dev.conduit.server.platform.TenantAdminService tenantAdmin;

    private TransactionTemplate tx;
    private long tenant;
    private long deviceId;
    private String deviceKey;
    private AlarmRule rule;
    private StreamRef ref;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        tenant = createTenant("aw");
        TestDevice d = createDevice(tenant, "ENABLED");
        deviceKey = d.deviceKey();
        deviceId = jdbc.queryForObject("select id from device where device_key = ?", Long.class, deviceKey);
        long productId = jdbc.queryForObject("select id from product where product_key = ?", Long.class,
                d.productKey());
        long ruleId = jdbc.queryForObject("""
                insert into alarm_rule (tenant_id, product_id, name, type, severity, params)
                values (?, ?, '油温过高', 'THRESHOLD', 'CRITICAL',
                        '{"property":"oilTemp","op":"GT","value":90,"durationMinutes":3}'::jsonb) returning id
                """, Long.class, tenant, productId);
        rule = new AlarmRule(ruleId, tenant, productId, d.productKey(), null, null, "油温过高", RuleType.THRESHOLD,
                Severity.CRITICAL, true, new ThresholdParams("oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 0),
                List.of(), 1);
        // 每个用例一条专用的流（epoch 取很大的随机值），不与其他测试的租约冲突
        ref = new StreamRef(9_000_000 + ThreadLocalRandom.current().nextInt(1_000_000), 0);
    }

    @AfterEach
    void cleanLease() {
        jdbc.update("delete from rule_stream_lease where epoch = ?", ref.epoch());
    }

    /** 在该租户上下文的事务里执行（模拟副作用事务：先绑定租户、再开事务）。 */
    private void inTx(Runnable action) {
        TenantContext.runAs(tenant, () -> tx.executeWithoutResult(s -> action.run()));
    }

    private String key(String kind, long at) {
        return "alarm:" + rule.id() + ":" + deviceKey + ":" + kind + ":" + at;
    }

    private int count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Integer.class, args);
    }

    private int alarms(String status) {
        return count("select count(*) from alarm where rule_id = ? and device_id = ? and status = ?", rule.id(),
                deviceId, status);
    }

    private int events(String kind) {
        return count("select count(*) from alarm_event e join alarm a on a.id = e.alarm_id "
                + "where a.rule_id = ? and a.device_id = ? and e.kind = ?", rule.id(), deviceId, kind);
    }

    private int notifications(String event) {
        return count("select count(*) from alarm_notification where rule_id = ? and device_id = ? and event = ? "
                + "and status = 'PENDING' and next_attempt_at is not null", rule.id(), deviceId, event);
    }

    private int keyRows(String effectKey) {
        return count("select count(*) from alarm_effect_key where effect_key = ? and tenant_id = ?", effectKey, tenant);
    }

    private void open(long at) {
        inTx(() -> writer.open(key("OPENED", at), rule, deviceId, at, "93", "绕组温度 93 ℃ > 90 ℃ 持续 3 分钟"));
    }

    /**
     * 产生过告警的租户：删掉规则、设备、产品之后可以删除租户，副作用键行随租户级联删除（V22 外键 on delete cascade）；
     * 保留期清理用的 created_at 索引存在。
     */
    @Test
    void tenantWithAlarmsCanBeDeleted() {
        open(T1);
        assertThat(keyRows(key("OPENED", T1))).isEqualTo(1);
        jdbc.update("delete from device where id = ?", deviceId);
        jdbc.update("delete from alarm_rule where id = ?", rule.id());
        jdbc.update("delete from product where id = ?", rule.productId());
        String code = jdbc.queryForObject("select code from tenant where id = ?", String.class, tenant);
        assertThatCode(() -> tenantAdmin.delete(code)).doesNotThrowAnyException();
        assertThat(count("select count(*) from tenant where id = ?", tenant)).isZero();
        assertThat(count("select count(*) from alarm_effect_key where tenant_id = ?", tenant)).isZero();
        assertThat(count("select count(*) from pg_indexes where tablename = 'alarm_effect_key' "
                + "and indexdef like '%(created_at)%'")).isEqualTo(1);
    }

    @Test
    void sameEffectKeyTwiceAppliesOnce() {
        open(T1);
        open(T1);
        assertThat(alarms("ACTIVE")).isEqualTo(1);
        assertThat(events("OPENED")).isEqualTo(1);
        assertThat(notifications("OPENED")).isEqualTo(1);
        assertThat(keyRows(key("OPENED", T1))).isEqualTo(1);
        Map<String, Object> a = jdbc.queryForMap("select * from alarm where rule_id = ?", rule.id());
        assertThat(a).containsEntry("tenant_id", tenant).containsEntry("rule_name", "油温过高")
                .containsEntry("rule_type", "THRESHOLD").containsEntry("severity", "CRITICAL")
                .containsEntry("product_id", rule.productId()).containsEntry("open_value", "93")
                .containsEntry("open_message", "绕组温度 93 ℃ > 90 ℃ 持续 3 分钟");
        assertThat(((Timestamp) a.get("opened_at")).getTime()).isEqualTo(T1);
    }

    @Test
    void openWhileActiveWritesNoteOnly() {
        open(T1);
        open(T1 + 60_000);
        assertThat(alarms("ACTIVE")).isEqualTo(1);
        assertThat(events("OPENED")).isEqualTo(1);
        assertThat(events("NOTE")).isEqualTo(1);
        assertThat(jdbc.queryForObject("select e.message from alarm_event e join alarm a on a.id = e.alarm_id "
                + "where a.rule_id = ? and e.kind = 'NOTE'", String.class, rule.id())).isEqualTo("重复开启已忽略");
        assertThat(notifications("OPENED")).isEqualTo(1);
        assertThat(keyRows(key("OPENED", T1 + 60_000))).isEqualTo(1);
    }

    @Test
    void recoverWithoutActiveWritesKeyOnly() {
        inTx(() -> writer.recover(key("RECOVERED", T1), rule, deviceId, T1, "80", "恢复"));
        assertThat(keyRows(key("RECOVERED", T1))).isEqualTo(1);
        assertThat(count("select count(*) from alarm where rule_id = ?", rule.id())).isZero();
        assertThat(count("select count(*) from alarm_notification where rule_id = ?", rule.id())).isZero();
    }

    @Test
    void recoverWithoutAckLeavesAlarmPendingAck() {
        open(T1);
        inTx(() -> writer.recover(key("RECOVERED", T1 + 120_000), rule, deviceId, T1 + 120_000, "80", "恢复"));
        inTx(() -> writer.recover(key("RECOVERED", T1 + 120_000), rule, deviceId, T1 + 120_000, "80", "恢复"));
        assertThat(alarms("RECOVERED")).isEqualTo(1);
        Map<String, Object> a = jdbc.queryForMap("select * from alarm where rule_id = ?", rule.id());
        assertThat(((Timestamp) a.get("recovered_at")).getTime()).isEqualTo(T1 + 120_000);
        assertThat(a).containsEntry("recover_value", "80").containsEntry("recover_reason", "恢复")
                .containsEntry("closed_at", null);
        assertThat(events("RECOVERED")).isEqualTo(1);
        assertThat(events("CLOSED")).isZero();
        assertThat(notifications("RECOVERED")).isEqualTo(1);
        // 恢复之后可以再开一条新告警
        open(T1 + 180_000);
        assertThat(alarms("ACTIVE")).isEqualTo(1);
        assertThat(alarms("RECOVERED")).isEqualTo(1);
    }

    @Test
    void recoverAfterAckClosesAlarm() {
        open(T1);
        jdbc.update("update alarm set acked_at = ?, acked_by_name = 'ops' where rule_id = ?",
                new Timestamp(T1 + 60_000), rule.id());
        inTx(() -> writer.recover(key("RECOVERED", T1 + 120_000), rule, deviceId, T1 + 120_000, "80", "恢复"));
        Map<String, Object> a = jdbc.queryForMap("select * from alarm where rule_id = ?", rule.id());
        assertThat(a).containsEntry("status", "RECOVERED");
        // 关闭时刻取恢复与确认中较晚的
        assertThat(((Timestamp) a.get("closed_at")).getTime()).isEqualTo(T1 + 120_000);
        assertThat(events("RECOVERED")).isEqualTo(1);
        assertThat(events("CLOSED")).isEqualTo(1);
        assertThat(notifications("RECOVERED")).isEqualTo(1);
    }

    @Test
    void noteGoesToActiveAlarmOnly() {
        inTx(() -> writer.note(key("NOTE", T1), rule.id(), deviceId, T1, "仍未达标（12.5）"));
        assertThat(keyRows(key("NOTE", T1))).isEqualTo(1);
        assertThat(count("select count(*) from alarm_event where tenant_id = ?", tenant)).isZero();
        open(T1);
        inTx(() -> writer.note(key("NOTE", T1 + 1), rule.id(), deviceId, T1 + 1, "仍未达标（12.5）"));
        inTx(() -> writer.note(key("NOTE", T1 + 1), rule.id(), deviceId, T1 + 1, "仍未达标（12.5）"));
        assertThat(events("NOTE")).isEqualTo(1);
        assertThat(count("select count(*) from alarm_notification where rule_id = ?", rule.id())).isEqualTo(1);
    }

    @Test
    void noDuplicateKeyExceptionEscapes() {
        // 库里已有活跃告警（处理器状态与库不一致），经带栅栏的正式副作用实现再开一条
        open(T1);
        long token = leases.claim(ref.epoch(), ref.index(), "aw", 30);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        Effects fx = new FencedEffects(tx, leases, "aw", ref, token, new RuleRuntimeMetrics(meters))
                .create(new SlotState(0), deviceKey, "rule.threshold");

        assertThatCode(() -> alarmEffects.open(fx, tenant, rule, deviceKey, deviceId, T1 + 60_000, "95", "再次满足"))
                .doesNotThrowAnyException();
        // 事务提交了（不是被当作「已做过」回滚）：键行与 NOTE 都在
        assertThat(keyRows(key("OPENED", T1 + 60_000))).isEqualTo(1);
        assertThat(events("NOTE")).isEqualTo(1);
        assertThat(alarms("ACTIVE")).isEqualTo(1);
        assertThat(meters.get("conduit.rules.runtime.effects").tag("result", "applied").counter().count())
                .isEqualTo(1.0);
        assertThat(meters.find("conduit.rules.runtime.effects").tag("result", "duplicate").counter()).satisfiesAnyOf(
                c -> assertThat(c).isNull(), c -> assertThat(c.count()).isZero());

        // 经同一实现的恢复与重放：恢复一次，重放同一键不再写
        alarmEffects.recover(fx, tenant, rule, deviceKey, deviceId, T1 + 120_000, "80", "恢复");
        alarmEffects.recover(fx, tenant, rule, deviceKey, deviceId, T1 + 120_000, "80", "恢复");
        assertThat(alarms("RECOVERED")).isEqualTo(1);
        assertThat(events("RECOVERED")).isEqualTo(1);
        assertThat(notifications("RECOVERED")).isEqualTo(1);
        assertThat(TenantContext.get()).isNull();
    }
}
