package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * 规则运行时的告警写入（V0.5-B spec 4.3、5.1）。三个方法都在副作用事务内调用（{@code Effects.sideEffect} 的动作），
 * 调用方已绑定事件租户；这里不开事务、不切换租户、不进系统模式，也不逐条记 INFO（每条 DEBUG）。
 *
 * <p><b>恰好一次</b>：每个方法第一步以 {@code ON CONFLICT DO NOTHING} 写 effectKey 键行，影响 0 行即返回（之前已做过）。
 * 之后的写入不得让任何唯一约束抛 {@code DuplicateKeyException}（运行时会把它当作「已做过」整体回滚，连键行也丢），因此：
 * <ul>
 *   <li>开启：库里已有活跃告警时不新建，只在该告警时间线记 NOTE「重复开启已忽略」、不写通知；</li>
 *   <li>恢复：没有活跃告警时只写键行；</li>
 *   <li>活跃告警的插入与恢复都是带条件的单条语句，与并发的清理任务 / 确认操作冲突时按影响行数处理。</li>
 * </ul>
 * 处理器状态里的「告警开着」只是提示，开启与恢复一律以数据库中的活跃告警为准。
 */
@Component
public class AlarmWriter {

    private static final Logger log = LoggerFactory.getLogger(AlarmWriter.class);
    /** 开启时库里已有活跃告警时记的系统备注。 */
    static final String DUPLICATE_OPEN_NOTE = "重复开启已忽略";
    /** 值列宽（varchar(64)）。 */
    private static final int VALUE_LEN = 64;
    /** 说明、恢复原因与备注列宽（varchar(256)）。 */
    private static final int MESSAGE_LEN = 256;

    private final AlarmEffectKeyMapper keys;
    private final AlarmMapper alarms;
    private final AlarmEventMapper events;
    private final AlarmNotificationMapper notifications;

    public AlarmWriter(AlarmEffectKeyMapper keys, AlarmMapper alarms, AlarmEventMapper events,
                       AlarmNotificationMapper notifications) {
        this.keys = keys;
        this.alarms = alarms;
        this.events = events;
        this.notifications = notifications;
    }

    /**
     * 开启告警：新建 ACTIVE 告警（规则名称、类型、级别取快照）、时间线 OPENED、一条 PENDING 通知（下次尝试时刻 = 数据库 now()）。
     * 已有活跃告警时只在它的时间线记 NOTE「重复开启已忽略」。
     *
     * @param at      告警时刻（数据时间，毫秒）
     * @param value   触发时的值（截断到 64 字符）
     * @param message 说明，如「绕组温度 92.3 ℃ > 90 ℃ 持续 3 分钟」（截断到 256 字符）
     */
    public void open(String effectKey, AlarmRule rule, long deviceId, long at, String value, String message) {
        long tenantId = TenantContext.require();
        if (keys.insertIfAbsent(effectKey, tenantId) == 0) {
            log.debug("Alarm effect {} already applied, skipped", effectKey);
            return;
        }
        OffsetDateTime time = time(at);
        String v = cut(value, VALUE_LEN);
        AlarmEntity existing = active(rule.id(), deviceId);
        if (existing == null) {
            AlarmEntity a = new AlarmEntity();
            a.setTenantId(tenantId);
            a.setRuleId(rule.id());
            a.setRuleName(rule.name());
            a.setRuleType(rule.type().name());
            a.setSeverity(rule.severity().name());
            a.setProductId(rule.productId());
            a.setDeviceId(deviceId);
            a.setOpenedAt(time);
            a.setOpenValue(v);
            a.setOpenMessage(cut(message, MESSAGE_LEN));
            if (alarms.insertActiveIfAbsent(a) == 1) {
                event(tenantId, a.getId(), "OPENED", time, v, a.getOpenMessage());
                notification(tenantId, a.getId(), rule.id(), deviceId, "OPENED");
                log.debug("Alarm opened: id={} rule={} device={} at={}", a.getId(), rule.id(), deviceId, at);
                return;
            }
            // 读与插入之间别处开了一条（极少见）：按「已有活跃告警」处理
            existing = active(rule.id(), deviceId);
            if (existing == null) {
                return;
            }
        }
        event(tenantId, existing.getId(), "NOTE", time, v, DUPLICATE_OPEN_NOTE);
        log.debug("Alarm open ignored, already active: id={} rule={} device={}", existing.getId(), rule.id(),
                deviceId);
    }

    /**
     * 恢复告警：活跃告警记为已恢复，时间线 RECOVERED、一条 PENDING 通知；已确认的同时写关闭时刻（恢复与确认中较晚的）
     * 与时间线 CLOSED。没有活跃告警时只写键行。
     *
     * @param at     恢复时刻（数据时间，毫秒）
     * @param value  恢复时的值（截断到 64 字符）
     * @param reason 恢复原因（截断到 256 字符）
     */
    public void recover(String effectKey, AlarmRule rule, long deviceId, long at, String value, String reason) {
        long tenantId = TenantContext.require();
        if (keys.insertIfAbsent(effectKey, tenantId) == 0) {
            log.debug("Alarm effect {} already applied, skipped", effectKey);
            return;
        }
        AlarmEntity a = active(rule.id(), deviceId);
        if (a == null) {
            return;
        }
        OffsetDateTime time = time(at);
        String v = cut(value, VALUE_LEN);
        String r = cut(reason, MESSAGE_LEN);
        if (alarms.recoverActive(a.getId(), time, v, r) == 0) {
            return;
        }
        event(tenantId, a.getId(), "RECOVERED", time, v, r);
        OffsetDateTime closedAt = alarms.selectById(a.getId()).getClosedAt();
        if (closedAt != null) {
            event(tenantId, a.getId(), "CLOSED", closedAt, null, null);
        }
        notification(tenantId, a.getId(), rule.id(), deviceId, "RECOVERED");
        log.debug("Alarm recovered: id={} rule={} device={} at={} closed={}", a.getId(), rule.id(), deviceId, at,
                closedAt != null);
    }

    /**
     * 在活跃告警的时间线记一行系统备注（如按日累计「仍未达标（当日值）」），不写通知；没有活跃告警时只写键行。
     *
     * @param at      备注时刻（数据时间，毫秒）
     * @param message 备注（截断到 256 字符）
     */
    public void note(String effectKey, long ruleId, long deviceId, long at, String message) {
        long tenantId = TenantContext.require();
        if (keys.insertIfAbsent(effectKey, tenantId) == 0) {
            log.debug("Alarm effect {} already applied, skipped", effectKey);
            return;
        }
        AlarmEntity a = active(ruleId, deviceId);
        if (a != null) {
            event(tenantId, a.getId(), "NOTE", time(at), null, cut(message, MESSAGE_LEN));
        }
    }

    /** 该（规则，设备）当前的活跃告警，没有返回 null。 */
    private AlarmEntity active(long ruleId, long deviceId) {
        return alarms.selectOne(new LambdaQueryWrapper<AlarmEntity>()
                .eq(AlarmEntity::getRuleId, ruleId)
                .eq(AlarmEntity::getDeviceId, deviceId)
                .eq(AlarmEntity::getStatus, "ACTIVE"));
    }

    private void event(long tenantId, long alarmId, String kind, OffsetDateTime at, String value, String message) {
        AlarmEventEntity e = new AlarmEventEntity();
        e.setTenantId(tenantId);
        e.setAlarmId(alarmId);
        e.setKind(kind);
        e.setAt(at);
        e.setValue(value);
        e.setMessage(message);
        events.insert(e);
    }

    /** 写一条 PENDING 通知；{@code next_attempt_at} 与 {@code created_at} 取列缺省值（数据库 now()），发送器随即认领。 */
    private void notification(long tenantId, long alarmId, long ruleId, long deviceId, String event) {
        AlarmNotificationEntity n = new AlarmNotificationEntity();
        n.setTenantId(tenantId);
        n.setAlarmId(alarmId);
        n.setRuleId(ruleId);
        n.setDeviceId(deviceId);
        n.setEvent(event);
        n.setStatus("PENDING");
        n.setAttempts(0);
        notifications.insert(n);
    }

    private static OffsetDateTime time(long millis) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
    }

    /** 截断到列宽：按 UTF-16 单元截，码点数不会超过 varchar 的字符上限；代理对被截开时去掉落单的高位。 */
    static String cut(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        int end = Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max;
        return s.substring(0, end);
    }
}
