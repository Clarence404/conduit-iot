package dev.conduit.server.transfer;

import dev.conduit.server.collector.CollectorDtos.PointSpec;
import dev.conduit.server.collector.OpcUaDtos.NodeSpec;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.thingmodel.ThingModelDtos.PropertyRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceRequest;

import java.util.List;

/**
 * 配置文件（V0.7-C spec 第 6 节）：对象之间只用编码、产品 Key、名称引用，不含数据库 id、密钥、邮箱与用户。
 * 没选的内容为 null、不写出。改结构时加大 {@link #VERSION}，并保留读旧版本的能力。
 *
 * @param format     固定为 {@link #FORMAT}
 * @param exportedAt 导出时刻（ISO-8601），只供人看
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConfigFile(String format, Integer version, String exportedAt, Source source, List<CustomerItem> customers,
                         List<ProjectItem> projects, List<SiteItem> sites, List<AssetItem> assets, List<RoleItem> roles,
                         List<ProductItem> products, List<RuleItem> alarmRules, List<DashboardItem> dashboards,
                         List<ReportItem> reportSchedules) {

    public static final String FORMAT = "conduit-config";
    /**
     * 2：产品属性带计算字段的公式（V0.5-C）；3：产品带 HTTP 离线时长（V1.1-A）；4：产品带 Modbus 点表（V1.1-B）；
     * 5：产品带 OPC UA 点表（V1.1-C）。
     */
    public static final int VERSION = 6;

    /** 来源租户的名称，只供人看。 */
    public record Source(String tenant) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CustomerItem(String code, String name, String status) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProjectItem(String code, String name, String customerCode, String status) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SiteItem(String code, String name, String projectCode, String timezone, String status) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AssetItem(String code, String name, String siteCode, String parentCode, String type, String status) {
    }

    /** 自定义角色（内置角色不导出）；{@code scopes} 为可绑定的范围，如 {@code PROJECT,SITE}。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RoleItem(String roleKey, String name, String scopes, String status, List<String> permissions) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProductItem(String productKey, String name, String description, String codec, String nodeType,
                              Integer httpOfflineMinutes, String protocol, List<PropertyRequest> properties, List<ServiceRequest> services,
                              List<PointSpec> modbusPoints, List<NodeSpec> opcuaPoints) {
    }

    /** 告警规则；项目与站点都没有 = 该产品全部设备。{@code enabled} 为来源的启停状态。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RuleItem(String name, String productKey, String type, String severity, String projectCode,
                           String siteCode, JsonNode params, String description, Boolean enabled) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DashboardItem(String name, String description, String projectCode, String siteCode, JsonNode layout) {
    }

    /** 报表计划；收件人与负责人不导出。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ReportItem(String name, String description, String type, String projectCode, String siteCode,
                             JsonNode params, String frequency, Integer weekday, String sendTime, String timezone) {
    }

    /** 各类配置的总项数（产品的属性与服务不另计）。 */
    int size() {
        int n = 0;
        for (List<?> items : java.util.Arrays.asList(customers, projects, sites, assets, roles, products, alarmRules,
                dashboards, reportSchedules)) {
            n += items == null ? 0 : items.size();
        }
        return n;
    }
}
