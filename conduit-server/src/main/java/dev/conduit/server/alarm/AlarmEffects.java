package dev.conduit.server.alarm;

import dev.conduit.server.rules.runtime.Effects;
import dev.conduit.server.tenant.TenantContext;
import org.springframework.stereotype.Component;

/**
 * 处理器发出告警副作用的入口（V0.5-B spec 4.3）：由事件数据组装确定性的 effectKey
 * {@code alarm:{ruleId}:{deviceKey}:{OPENED|RECOVERED|NOTE}:{时刻毫秒}}，在事件租户上下文中经
 * {@link Effects#sideEffect} 调用 {@link AlarmWriter}。先绑定租户、再由运行时开副作用事务，事务内不切换租户。
 * 重放同一段消息得到相同的键，键行已存在即跳过。
 */
@Component
public class AlarmEffects {

    private final AlarmWriter writer;

    public AlarmEffects(AlarmWriter writer) {
        this.writer = writer;
    }

    /** 组装 effectKey；{@code kind} 为 OPENED / RECOVERED / NOTE，{@code at} 为由事件数据得出的告警时刻。 */
    public static String key(long ruleId, String deviceKey, String kind, long at) {
        return "alarm:" + ruleId + ":" + deviceKey + ":" + kind + ":" + at;
    }

    /** 开启告警（键种类 OPENED），语义见 {@link AlarmWriter#open}。 */
    public void open(Effects fx, long tenantId, AlarmRule rule, String deviceKey, long deviceId, long at,
                     String value, String message) {
        String key = key(rule.id(), deviceKey, "OPENED", at);
        TenantContext.runAs(tenantId, () -> fx.sideEffect(key,
                () -> writer.open(key, rule, deviceId, at, value, message)));
    }

    /** 恢复告警（键种类 RECOVERED），语义见 {@link AlarmWriter#recover}。 */
    public void recover(Effects fx, long tenantId, AlarmRule rule, String deviceKey, long deviceId, long at,
                        String value, String reason) {
        String key = key(rule.id(), deviceKey, "RECOVERED", at);
        TenantContext.runAs(tenantId, () -> fx.sideEffect(key,
                () -> writer.recover(key, rule, deviceId, at, value, reason)));
    }

    /** 在活跃告警时间线记系统备注（键种类 NOTE），语义见 {@link AlarmWriter#note}。 */
    public void note(Effects fx, long tenantId, long ruleId, String deviceKey, long deviceId, long at,
                     String message) {
        String key = key(ruleId, deviceKey, "NOTE", at);
        TenantContext.runAs(tenantId, () -> fx.sideEffect(key,
                () -> writer.note(key, ruleId, deviceId, at, message)));
    }
}
