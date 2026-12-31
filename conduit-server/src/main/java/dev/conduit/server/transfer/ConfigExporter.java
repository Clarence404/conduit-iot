package dev.conduit.server.transfer;

import dev.conduit.server.collector.CollectorDtos.PointSpec;
import dev.conduit.server.collector.CollectorService;
import dev.conduit.server.collector.ModbusPoint;
import dev.conduit.server.collector.ModbusPointMapper;
import dev.conduit.server.collector.OpcUaDtos.NodeSpec;
import dev.conduit.server.collector.OpcUaPoint;
import dev.conduit.server.collector.OpcUaPointMapper;
import dev.conduit.server.collector.OpcUaService;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.alarm.AlarmRuleEntity;
import dev.conduit.server.alarm.AlarmRuleMapper;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.dashboard.Dashboard;
import dev.conduit.server.dashboard.DashboardMapper;
import dev.conduit.server.organization.Asset;
import dev.conduit.server.organization.AssetMapper;
import dev.conduit.server.organization.Customer;
import dev.conduit.server.organization.CustomerMapper;
import dev.conduit.server.organization.Project;
import dev.conduit.server.organization.ProjectMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.report.ReportSchedule;
import dev.conduit.server.report.ReportScheduleMapper;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.thingmodel.ProductPropertyMapper;
import dev.conduit.server.thingmodel.ServiceDefinition;
import dev.conduit.server.thingmodel.ServiceDefinitionMapper;
import dev.conduit.server.thingmodel.ThingModelDtos.PropertyRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceRequest;
import dev.conduit.server.transfer.ConfigFile.AssetItem;
import dev.conduit.server.transfer.ConfigFile.CustomerItem;
import dev.conduit.server.transfer.ConfigFile.DashboardItem;
import dev.conduit.server.transfer.ConfigFile.ProductItem;
import dev.conduit.server.transfer.ConfigFile.ProjectItem;
import dev.conduit.server.transfer.ConfigFile.ReportItem;
import dev.conduit.server.transfer.ConfigFile.RoleItem;
import dev.conduit.server.transfer.ConfigFile.RuleItem;
import dev.conduit.server.transfer.ConfigFile.SiteItem;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 把当前租户的配置读成 {@link ConfigFile}（V0.7-C）。顺序固定（按编码、名称），同样的配置导出两次只有导出时刻不同，
 * 便于放进版本库比较。导入时也用它读出目标租户的现状来判断「不变」。只读数据库，权限由调用方先检查。
 */
@Component
class ConfigExporter {

    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private final CustomerMapper customers;
    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final AssetMapper assets;
    private final AuthorizationService authorization;
    private final ProductMapper products;
    private final ProductPropertyMapper properties;
    private final ServiceDefinitionMapper services;
    private final AlarmRuleMapper rules;
    private final DashboardMapper dashboards;
    private final ReportScheduleMapper reports;
    private final TenantMapper tenants;
    private final Clock clock;

    private final ModbusPointMapper modbusPoints;
    private final OpcUaPointMapper opcuaPoints;

    ConfigExporter(CustomerMapper customers, ProjectMapper projects, SiteMapper sites, AssetMapper assets,
                   AuthorizationService authorization, ProductMapper products, ProductPropertyMapper properties,
                   ServiceDefinitionMapper services, ModbusPointMapper modbusPoints, OpcUaPointMapper opcuaPoints, AlarmRuleMapper rules, DashboardMapper dashboards,
                   ReportScheduleMapper reports, TenantMapper tenants, Clock clock) {
        this.customers = customers;
        this.modbusPoints = modbusPoints;
        this.opcuaPoints = opcuaPoints;
        this.projects = projects;
        this.sites = sites;
        this.assets = assets;
        this.authorization = authorization;
        this.products = products;
        this.properties = properties;
        this.services = services;
        this.rules = rules;
        this.dashboards = dashboards;
        this.reports = reports;
        this.tenants = tenants;
        this.clock = clock;
    }

    /**
     * 读出所选内容。
     *
     * @param productKeys 只带这些产品及其规则；空 = 全部
     */
    ConfigFile read(Set<ConfigSection> sections, Set<String> productKeys) {
        boolean org = sections.contains(ConfigSection.ORGANIZATION);
        boolean needCodes = org || sections.stream().anyMatch(s -> s == ConfigSection.ALARM_RULES
                || s == ConfigSection.DASHBOARDS || s == ConfigSection.REPORT_SCHEDULES);
        List<Project> projectRows = !needCodes ? List.of()
                : projects.selectList(new LambdaQueryWrapper<Project>().orderByAsc(Project::getCode));
        List<Site> siteRows = !needCodes ? List.of()
                : sites.selectList(new LambdaQueryWrapper<Site>().orderByAsc(Site::getCode));
        Map<Long, String> projectCodes = index(projectRows, Project::getId, Project::getCode);
        Map<Long, String> siteCodes = index(siteRows, Site::getId, Site::getCode);
        List<Product> productRows = !sections.contains(ConfigSection.PRODUCTS)
                && !sections.contains(ConfigSection.ALARM_RULES) ? List.of()
                : products.selectList(new LambdaQueryWrapper<Product>().orderByAsc(Product::getName)
                .orderByAsc(Product::getProductKey)).stream()
                .filter(p -> productKeys.isEmpty() || productKeys.contains(p.getProductKey())).toList();
        List<Customer> customerRows = org
                ? customers.selectList(new LambdaQueryWrapper<Customer>().orderByAsc(Customer::getCode)) : List.of();
        Map<Long, String> customerCodes = index(customerRows, Customer::getId, Customer::getCode);
        List<Asset> assetRows = org
                ? assets.selectList(new LambdaQueryWrapper<Asset>().orderByAsc(Asset::getCode)) : List.of();
        Map<Long, String> assetCodes = index(assetRows, Asset::getId, Asset::getCode);
        return new ConfigFile(ConfigFile.FORMAT, ConfigFile.VERSION,
                OffsetDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS).toString(),
                new ConfigFile.Source(tenants.selectById(TenantContext.require()).getName()),
                !org ? null : customerRows.stream()
                        .map(c -> new CustomerItem(c.getCode(), c.getName(), c.getStatus())).toList(),
                !org ? null : projectRows.stream().map(p -> new ProjectItem(p.getCode(), p.getName(),
                        customerCodes.get(p.getCustomerId()), p.getStatus())).toList(),
                !org ? null : siteRows.stream().map(s -> new SiteItem(s.getCode(), s.getName(),
                        projectCodes.get(s.getProjectId()), s.getTimezone(), s.getStatus())).toList(),
                !org ? null : assetRows.stream().map(a -> new AssetItem(a.getCode(), a.getName(),
                        siteCodes.get(a.getSiteId()), assetCodes.get(a.getParentId()), a.getType(), a.getStatus()))
                        .toList(),
                sections.contains(ConfigSection.ROLES) ? roles() : null,
                sections.contains(ConfigSection.PRODUCTS) ? productItems(productRows) : null,
                sections.contains(ConfigSection.ALARM_RULES) ? ruleItems(productRows, projectCodes, siteCodes) : null,
                !sections.contains(ConfigSection.DASHBOARDS) ? null
                        : dashboards.selectList(new LambdaQueryWrapper<Dashboard>().orderByAsc(Dashboard::getName))
                        .stream().map(d -> new DashboardItem(d.getName(), d.getDescription(),
                                projectCodes.get(d.getScopeProjectId()), siteCodes.get(d.getScopeSiteId()),
                                d.getLayout())).toList(),
                !sections.contains(ConfigSection.REPORT_SCHEDULES) ? null
                        : reports.selectList(new LambdaQueryWrapper<ReportSchedule>()
                        .orderByAsc(ReportSchedule::getName)).stream()
                        .map(r -> new ReportItem(r.getName(), r.getDescription(), r.getType().name(),
                                projectCodes.get(r.getScopeProjectId()), siteCodes.get(r.getScopeSiteId()),
                                r.getParams(), r.getFrequency().name(), r.getWeekday(),
                                r.getSendTime().format(HH_MM), r.getTimezone())).toList());
    }

    /** 自定义角色，按角色键排序；权限码也排序。 */
    private List<RoleItem> roles() {
        return authorization.roles().stream().filter(r -> !Boolean.TRUE.equals(r.get("built_in")))
                .map(r -> new RoleItem((String) r.get("role_key"), (String) r.get("name"),
                        (String) r.get("scope_mask"), (String) r.get("status"),
                        ((Collection<?>) r.get("permissions")).stream().map(String::valueOf).sorted().toList()))
                .sorted(java.util.Comparator.comparing(RoleItem::roleKey)).toList();
    }

    private List<ProductItem> productItems(List<Product> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> ids = rows.stream().map(Product::getId).toList();
        Map<Long, List<PropertyRequest>> props = properties.selectList(new LambdaQueryWrapper<ProductProperty>()
                        .in(ProductProperty::getProductId, ids).orderByAsc(ProductProperty::getId)).stream()
                .collect(Collectors.groupingBy(ProductProperty::getProductId,
                        Collectors.mapping(PropertyRequest::of, Collectors.toList())));
        Map<Long, List<ServiceRequest>> svcs = services.selectList(new LambdaQueryWrapper<ServiceDefinition>()
                        .in(ServiceDefinition::getProductId, ids).orderByAsc(ServiceDefinition::getId)).stream()
                .collect(Collectors.groupingBy(ServiceDefinition::getProductId,
                        Collectors.mapping(ServiceRequest::of, Collectors.toList())));
        // 没有点表的产品不写这一项
        Map<Long, List<PointSpec>> points = modbusPoints.selectList(new LambdaQueryWrapper<ModbusPoint>()
                        .in(ModbusPoint::getProductId, ids).orderByAsc(ModbusPoint::getId)).stream()
                .collect(Collectors.groupingBy(ModbusPoint::getProductId,
                        Collectors.mapping(CollectorService::spec, Collectors.toList())));
        Map<Long, List<NodeSpec>> nodes = opcuaPoints.selectList(new LambdaQueryWrapper<OpcUaPoint>()
                        .in(OpcUaPoint::getProductId, ids).orderByAsc(OpcUaPoint::getId)).stream()
                .collect(Collectors.groupingBy(OpcUaPoint::getProductId,
                        Collectors.mapping(OpcUaService::spec, Collectors.toList())));
        return rows.stream().map(p -> new ProductItem(p.getProductKey(), p.getName(), p.getDescription(),
                p.getCodec(), p.getNodeType(), p.getHttpOfflineMinutes(), p.getProtocol(), props.getOrDefault(p.getId(), List.of()),
                svcs.getOrDefault(p.getId(), List.of()), points.get(p.getId()),
                nodes.get(p.getId()))).toList();
    }

    private List<RuleItem> ruleItems(List<Product> productRows, Map<Long, String> projectCodes,
                                     Map<Long, String> siteCodes) {
        Map<Long, String> keys = index(productRows, Product::getId, Product::getProductKey);
        return rules.selectList(new LambdaQueryWrapper<AlarmRuleEntity>().orderByAsc(AlarmRuleEntity::getName)
                        .orderByAsc(AlarmRuleEntity::getId)).stream()
                .filter(r -> keys.containsKey(r.getProductId()))
                .map(r -> new RuleItem(r.getName(), keys.get(r.getProductId()), r.getType(), r.getSeverity(),
                        projectCodes.get(r.getScopeProjectId()), siteCodes.get(r.getScopeSiteId()), r.getParams(),
                        r.getDescription(), Boolean.TRUE.equals(r.getEnabled()))).toList();
    }

    /** id → 编码；结果允许用 null 查询（查不到返回 null）。 */
    private static <T> Map<Long, String> index(List<T> rows, Function<T, Long> id, Function<T, String> code) {
        Map<Long, String> out = new java.util.HashMap<>();
        rows.forEach(r -> out.put(id.apply(r), code.apply(r)));
        return out;
    }
}
