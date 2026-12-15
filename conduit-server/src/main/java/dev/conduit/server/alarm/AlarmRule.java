package dev.conduit.server.alarm;

import dev.conduit.server.alarm.RuleParams.DailyParams;
import dev.conduit.server.alarm.RuleParams.OfflineParams;
import dev.conduit.server.alarm.RuleParams.ThresholdParams;

import java.nio.charset.StandardCharsets;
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
     * 判定指纹（spec 6.1）：类型与判定参数（属性、比较符、阈值、持续 / 恢复分钟、离线分钟、按日的算法 / 方向 / 限值）
     * 的 64 位 FNV-1a 哈希，与名称、级别、附加邮箱、通知设置、范围、版本无关。处理器在规则版本变化时比较指纹：
     * 相同只更新版本，不重新计时、不清当日累计；不同才按新参数重置。确定性（跨实例、跨 JVM 相同），从不为 0
     * （状态里的 0 表示「未知」，按已变处理）。
     */
    public long judgmentFingerprint() {
        String canonical = type.name() + '|' + switch (params) {
            case ThresholdParams t -> t.property() + '|' + t.op() + '|' + t.value() + '|' + t.durationMinutes() + '|'
                    + t.recoverMinutes();
            case OfflineParams o -> Integer.toString(o.offlineMinutes());
            case DailyParams d -> d.property() + '|' + d.method() + '|' + d.direction() + '|'
                    + Double.doubleToLongBits(d.limit());
        };
        long h = 0xcbf29ce484222325L;
        for (byte b : canonical.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xFF;
            h *= 0x100000001b3L;
        }
        return h == 0 ? 1 : h;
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
