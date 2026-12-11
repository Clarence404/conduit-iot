package dev.conduit.server.alarm;

import java.util.List;
import java.util.Objects;

/**
 * 规则缓存中的不可变规则快照（V0.5-B spec 6.2）。处理器的实例键为规则 id，{@code configVersion} 为 {@code version}。
 *
 * @param scopeProjectId 限定的项目；与 {@code scopeSiteId} 都为 null 表示该产品全部设备
 * @param scopeSiteId    限定的站点
 */
public record AlarmRule(long id, long tenantId, long productId, String productKey, Long scopeProjectId,
                        Long scopeSiteId, String name, RuleType type, Severity severity, boolean enabled,
                        RuleParams params, List<String> extraEmails, long version) {

    /** 规则范围是否覆盖给定设备位置：全产品、同项目或同站点。 */
    public boolean covers(DeviceScope scope) {
        if (scopeSiteId != null) {
            return scopeSiteId == scope.siteId();
        }
        if (scopeProjectId != null) {
            return scopeProjectId == scope.projectId();
        }
        return true;
    }

    /**
     * 由数据库实体生成快照。参数按库内结构读回（不检查属性类型），结构损坏时抛 IllegalArgumentException，
     * 由规则缓存跳过该规则并告警。
     */
    public static AlarmRule of(AlarmRuleEntity e, String productKey) {
        RuleType type = RuleType.valueOf(e.getType());
        return new AlarmRule(e.getId(), e.getTenantId(), e.getProductId(), productKey, e.getScopeProjectId(),
                e.getScopeSiteId(), e.getName(), type, Severity.valueOf(e.getSeverity()),
                Boolean.TRUE.equals(e.getEnabled()), RuleParams.parse(type, e.getParams(), null),
                e.getExtraEmails() == null ? List.of() : List.copyOf(e.getExtraEmails()),
                Objects.requireNonNull(e.getVersion()));
    }
}
