package dev.conduit.server.alarm.processor;

import dev.conduit.server.alarm.AlarmRule;
import dev.conduit.server.alarm.AlarmRuleCache;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.alarm.RuleType;
import dev.conduit.server.rules.runtime.DeviceEvent;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * 三个告警处理器共用的部分（V0.5-B spec 6.1）：实例键 = 适用规则 id 的十进制字符串，{@code configVersion} = 规则版本。
 *
 * <p><b>失败语义</b>：取设备映射或规则失败（数据库不可用、规则缓存尚未加载）时异常原样抛出，运行时据此从存档重放；
 * 不得返回空集合——引擎会据此丢掉这台设备全部规则的状态。只有设备确实已不存在时才返回空集合。
 */
@Component
public class RuleProcessorSupport {

    private final AlarmRuleCache rules;
    private final DeviceScopeCache scopes;

    public RuleProcessorSupport(AlarmRuleCache rules, DeviceScopeCache scopes) {
        this.rules = rules;
        this.scopes = scopes;
    }

    /**
     * 事件所属设备当前适用的该类型规则 id（启用、范围覆盖、属性仍在物模型中）。
     * 对所有消息类型都返回同一集合（非属性消息也不能让状态被丢弃）。
     *
     * @return 设备已不存在时为空集合
     * @throws RuntimeException 读设备映射或规则失败时原样抛出
     */
    public Set<String> instanceKeys(DeviceEvent e, RuleType type) {
        DeviceScope scope = scopes.of(e.tenantId(), e.deviceKey());
        if (scope == null) {
            return Set.of();
        }
        Set<String> keys = new LinkedHashSet<>();
        for (AlarmRule r : rules.applicable(e.tenantId(), e.productKey(), scope, type)) {
            keys.add(Long.toString(r.id()));
        }
        return keys;
    }

    /** 规则当前版本；规则不存在（或实例键不是规则 id）时为 -1。 */
    public long configVersion(String instanceKey) {
        long id = ruleId(instanceKey);
        return id < 0 ? -1 : rules.byId(id).map(AlarmRule::version).orElse(-1L);
    }

    /** 按事件租户取实例键对应的规则（含已停用的）；不存在、不属于该租户或实例键非法时为 empty。 */
    public Optional<AlarmRule> rule(long tenantId, String instanceKey) {
        long id = ruleId(instanceKey);
        return id < 0 ? Optional.empty() : rules.get(tenantId, id);
    }

    /** 设备的范围映射（含设备 id）；设备已不存在时为 null，读库失败时抛出。 */
    public DeviceScope scope(long tenantId, String deviceKey) {
        return scopes.of(tenantId, deviceKey);
    }

    /** 解析实例键为规则 id，非法时为 -1。 */
    static long ruleId(String instanceKey) {
        try {
            long id = Long.parseLong(instanceKey);
            return id > 0 ? id : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
