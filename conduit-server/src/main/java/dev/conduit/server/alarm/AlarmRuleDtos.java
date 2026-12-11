package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

/** 告警规则接口的请求与视图（V0.5-B）。 */
public final class AlarmRuleDtos {

    private AlarmRuleDtos() {
    }

    /**
     * 创建 / 全量修改请求（经 {@code BatchRequestReader} 严格读取：未声明的字段 400 UNKNOWN_FIELD，
     * 避免拼错的范围字段静默变成全产品规则）。
     *
     * @param name         名称，1～64 个字符
     * @param type         THRESHOLD / OFFLINE / DAILY；修改时可省略，给出则必须与原值相同
     * @param severity     CRITICAL / MAJOR / MINOR
     * @param productKey   产品标识；修改时可省略，给出则必须与原值相同
     * @param projectId    限定的项目 id（与 projectCode 二选一）
     * @param projectCode  限定的项目编码
     * @param siteId       限定的站点 id（与 siteCode 二选一）
     * @param siteCode     限定的站点编码；项目与站点都不填 = 该产品全部设备
     * @param params       类型参数，字段见 {@link RuleParams}
     * @param extraEmails  另填邮箱，0～10 个
     * @param description  说明，≤ 256 个字符
     * @param enabled      创建时缺省启用；修改时缺省保持原值
     */
    public record SaveRuleRequest(String name, String type, String severity, String productKey, Long projectId,
                                  String projectCode, Long siteId, String siteCode, JsonNode params,
                                  List<String> extraEmails, String description, Boolean enabled) {
    }

    /**
     * 规则视图。
     *
     * @param propertyMissing  规则引用的属性已不在产品物模型中（规则保留但不再触发）
     * @param activeAlarmCount 该规则当前的活跃告警数
     * @param permissions      enforce 授权模式下调用者对该规则范围持有的写权限（含 {@code rule.manage} 时可改可删）；shadow 模式为 null
     */
    public record RuleView(long id, String name, String type, String severity, boolean enabled, String productKey,
                           String productName, Long scopeProjectId, String scopeProjectCode, Long scopeSiteId,
                           String scopeSiteCode, JsonNode params, List<String> extraEmails, String description,
                           long version, boolean propertyMissing, long activeAlarmCount, String createdByName,
                           OffsetDateTime createdAt, OffsetDateTime updatedAt, Set<String> permissions) {
    }
}
