package dev.conduit.server.transfer;

import dev.conduit.server.collector.CollectorService;
import dev.conduit.server.collector.OpcUaService;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import dev.conduit.server.alarm.AlarmRuleDtos.SaveRuleRequest;
import dev.conduit.server.alarm.AlarmRuleEntity;
import dev.conduit.server.alarm.AlarmRuleMapper;
import dev.conduit.server.alarm.AlarmRuleService;
import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AppUserMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationService;
import dev.conduit.server.authorization.AuthorizationService.RoleInput;
import dev.conduit.server.dashboard.Dashboard;
import dev.conduit.server.dashboard.DashboardDtos.CreateDashboardRequest;
import dev.conduit.server.dashboard.DashboardDtos.ScopeRequest;
import dev.conduit.server.dashboard.DashboardDtos.UpdateDashboardRequest;
import dev.conduit.server.dashboard.DashboardMapper;
import dev.conduit.server.dashboard.DashboardService;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.organization.OrganizationDtos.SaveAssetRequest;
import dev.conduit.server.organization.OrganizationDtos.SaveCustomerRequest;
import dev.conduit.server.organization.OrganizationDtos.SaveProjectRequest;
import dev.conduit.server.organization.OrganizationDtos.SaveSiteRequest;
import dev.conduit.server.organization.OrganizationService;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductDtos.SaveProductRequest;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.report.ReportDtos.CreateReportRequest;
import dev.conduit.server.report.ReportDtos.ScheduleView;
import dev.conduit.server.report.ReportDtos.UpdateReportRequest;
import dev.conduit.server.report.ReportDtos.UserRef;
import dev.conduit.server.report.ReportSchedule;
import dev.conduit.server.report.ReportScheduleMapper;
import dev.conduit.server.report.ReportScheduleService;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.tenant.system.ProductLookupMapper;
import dev.conduit.server.thingmodel.ImportMode;
import dev.conduit.server.thingmodel.ServiceDefinitionService;
import dev.conduit.server.thingmodel.ThingModelCache;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ThingModelDocument;
import dev.conduit.server.thingmodel.ThingModelService;
import dev.conduit.server.transfer.ConfigFile.AssetItem;
import dev.conduit.server.transfer.ConfigFile.CustomerItem;
import dev.conduit.server.transfer.ConfigFile.DashboardItem;
import dev.conduit.server.transfer.ConfigFile.ProductItem;
import dev.conduit.server.transfer.ConfigFile.ProjectItem;
import dev.conduit.server.transfer.ConfigFile.ReportItem;
import dev.conduit.server.transfer.ConfigFile.RoleItem;
import dev.conduit.server.transfer.ConfigFile.RuleItem;
import dev.conduit.server.transfer.ConfigFile.SiteItem;
import dev.conduit.server.transfer.ConfigTransferDtos.Action;
import dev.conduit.server.transfer.ConfigTransferDtos.ImportResult;
import dev.conduit.server.transfer.ConfigTransferDtos.Item;
import dev.conduit.server.transfer.ConfigTransferDtos.Mode;
import dev.conduit.server.transfer.ConfigTransferDtos.Problem;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.ItemErrorsException;
import dev.conduit.server.web.LocalizedMessage;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validator;
import org.mybatis.spring.SqlSessionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 把 {@link ConfigFile} 导入当前租户（V0.7-C spec 第 4、8 节）。
 * <p><b>预览与导入是同一段代码</b>：在一个事务里真做一遍，预览最后整体撤销，因此预览通过的就能导入。每一项在自己的保存点里
 * 执行，失败只退回这一项；引用了它的后续项会因为找不到而同样成为「有问题」。逐项调用各业务服务，沿用它们的校验、权限与上限，
 * 不另写一套规则。从不删除目标里的任何东西。
 */
@Component
class ConfigImporter {

    private static final Logger log = LoggerFactory.getLogger(ConfigImporter.class);
    private static final Pattern PRODUCT_KEY = Pattern.compile("^[A-Za-z0-9_.-]{1,32}$");
    private static final int MAX_PROBLEMS = 20;

    private final ConfigExporter exporter;
    private final OrganizationService organization;
    private final AuthorizationService authorization;
    private final ProductService products;
    private final ProductMapper productMapper;
    private final ProductLookupMapper productLookup;
    private final ThingModelService thingModels;
    private final ThingModelCache thingModelCache;
    private final ServiceDefinitionService services;
    private final AlarmRuleService rules;
    private final AlarmRuleMapper ruleMapper;
    private final DashboardService dashboards;
    private final DashboardMapper dashboardMapper;
    private final ReportScheduleService reports;
    private final ReportScheduleMapper reportMapper;
    private final DeviceMapper devices;
    private final AppUserMapper users;
    private final TenantMapper tenants;
    private final Validator validator;
    private final ObjectMapper json;
    private final SqlSessionTemplate session;
    private final TransactionTemplate tx;
    private final TransactionTemplate savepoint;

    private final CollectorService collectors;
    private final OpcUaService opcua;

    ConfigImporter(ConfigExporter exporter, OrganizationService organization, AuthorizationService authorization,
                   ProductService products, ProductMapper productMapper, ProductLookupMapper productLookup,
                   CollectorService collectors, OpcUaService opcua, ThingModelService thingModels, ThingModelCache thingModelCache, ServiceDefinitionService services,
                   AlarmRuleService rules, AlarmRuleMapper ruleMapper, DashboardService dashboards,
                   DashboardMapper dashboardMapper, ReportScheduleService reports, ReportScheduleMapper reportMapper,
                   DeviceMapper devices, AppUserMapper users, TenantMapper tenants, Validator validator, ObjectMapper json,
                   SqlSessionTemplate session, PlatformTransactionManager transactions) {
        this.exporter = exporter;
        this.collectors = collectors;
        this.opcua = opcua;
        this.organization = organization;
        this.authorization = authorization;
        this.products = products;
        this.productMapper = productMapper;
        this.productLookup = productLookup;
        this.thingModels = thingModels;
        this.thingModelCache = thingModelCache;
        this.services = services;
        this.rules = rules;
        this.ruleMapper = ruleMapper;
        this.dashboards = dashboards;
        this.dashboardMapper = dashboardMapper;
        this.reports = reports;
        this.reportMapper = reportMapper;
        this.devices = devices;
        this.users = users;
        this.tenants = tenants;
        this.validator = validator;
        this.json = json;
        this.session = session;
        this.tx = new TransactionTemplate(transactions);
        this.savepoint = new TransactionTemplate(transactions);
        this.savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    /**
     * 预览或导入。
     *
     * @param digest 导入时为预览得到的摘要；null = 预览
     * @throws ApiException 409 {@code CONFIG_PREVIEW_STALE}（目标租户在预览之后有变化，或文件、选项与预览时不同）
     */
    ImportResult run(AuthPrincipal actor, ConfigFile file, Mode mode, boolean enableRules, String digest) {
        boolean commit = digest != null;
        Set<String> taken = takenProductKeys(file);
        long tenant = TenantContext.require();
        if (!commit) {
            log.info("Config import preview started, all following writes will be rolled back: tenant={} operator={}",
                    tenant, actor.username());
        }
        Run run = new Run(actor, file, mode, enableRules, taken);
        ImportResult result;
        try {
            result = thingModelCache.withLookup(
                    key -> productMapper.selectOne(new LambdaQueryWrapper<Product>().eq(Product::getProductKey, key)),
                    () -> tx.execute(status -> {
                        // 同一租户同时只有一个导入；其他新建也会等它，数量上限因此不会被冲破
                        tenants.lockById(tenant);
                        run.all();
                        ImportResult r = run.result(commit);
                        if (!commit) {
                            status.setRollbackOnly();
                        } else if (!r.digest().equals(digest)) {
                            throw ApiException.conflict("CONFIG_PREVIEW_STALE");
                        }
                        return r;
                    }));
        } catch (ConcurrencyFailureException e) {
            // 与界面上的修改互相等待被数据库中止：整体已撤销，重试即可
            throw ApiException.conflict("CONFIG_CONCURRENT_CHANGE");
        } finally {
            // 导入期间其他请求可能又缓存了旧的物模型，结束后再清一次
            run.touchedProducts.forEach(thingModelCache::evict);
        }
        // 不记文件里写的来源名称：内容不可信，可能很长或带换行
        log.info("Config import {}: tenant={} mode={} counts={} operator={}", commit ? "applied" : "preview finished",
                tenant, mode, result.counts(), actor.username());
        return result;
    }

    /** 文件里已被平台上任何租户占用的产品 Key（产品 Key 全平台唯一）；须在租户事务之外查。 */
    private Set<String> takenProductKeys(ConfigFile file) {
        Set<String> keys = list(file.products()).stream().map(ProductItem::productKey)
                .filter(k -> k != null && PRODUCT_KEY.matcher(k).matches()).collect(Collectors.toSet());
        if (keys.isEmpty()) {
            return Set.of();
        }
        return TenantContext.callAsSystem("config-import-product-key", () -> keys.stream()
                .filter(k -> productLookup.findByKeyAnyTenant(k) != null).collect(Collectors.toSet()));
    }

    private static <T> List<T> list(List<T> items) {
        return items == null ? List.of() : items;
    }

    private static String strip(String s) {
        return s == null ? null : s.strip();
    }

    /**
     * JSON 的规范文本：字段排序、去掉 null、数字按值写（50 与 50.0 相同——浏览器会把 50.0 写成 50，
     * 枚举值从库里读出是长整数）。
     */
    static String canonical(JsonNode node) {
        StringBuilder out = new StringBuilder();
        canonical(node, out);
        return out.toString();
    }

    private static void canonical(JsonNode node, StringBuilder out) {
        if (node.isObject()) {
            out.append('{');
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.stream().filter(n -> !node.get(n).isNull()).sorted().forEach(n -> {
                out.append(TextNode.valueOf(n)).append(':');
                canonical(node.get(n), out);
                out.append(',');
            });
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            node.forEach(n -> {
                canonical(n, out);
                out.append(',');
            });
            out.append(']');
        } else if (node.isDouble() && !Double.isFinite(node.doubleValue())) {
            // 1e999 读进来是无穷大，没有十进制写法；留给业务校验去拒绝
            out.append(node.asText());
        } else if (node.isNumber()) {
            BigDecimal value = node.decimalValue();
            // 不用 toPlainString：1e999999 会展开成一百万个字符
            out.append(value.signum() == 0 ? "0" : value.stripTrailingZeros().toString());
        } else {
            out.append(node);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static ScopeRequest scope(String projectCode, String siteCode) {
        return new ScopeRequest(projectCode == null && siteCode == null ? "TENANT" : null, projectCode, siteCode);
    }

    /** 一次预览或导入的状态。 */
    private final class Run {

        private final AuthPrincipal actor;
        private final ConfigFile file;
        private final Mode mode;
        private final boolean enableRules;
        private final Set<String> takenKeys;
        private final List<Item> items = new ArrayList<>();
        /** 摘要的原料：每项的处理结果，以及要覆盖的现有内容。 */
        private final StringBuilder trace = new StringBuilder();
        private final Set<String> seen = new HashSet<>();
        /** 文件里的产品 Key → 目标租户里的产品 Key。 */
        private final Map<String, String> productKeys = new HashMap<>();
        private final Set<String> failedProducts = new HashSet<>();
        final Set<String> touchedProducts = new LinkedHashSet<>();

        Run(AuthPrincipal actor, ConfigFile file, Mode mode, boolean enableRules, Set<String> takenKeys) {
            this.actor = actor;
            this.file = file;
            this.mode = mode;
            this.enableRules = enableRules;
            this.takenKeys = takenKeys;
        }

        void all() {
            ConfigFile now = exporter.read(EnumSet.copyOf(sections()), Set.of());
            trace.append(text(file)).append(mode).append(enableRules);
            organization(now);
            roles(now);
            products(now);
            rules(now);
            dashboards(now);
            reports(now);
        }

        /** 只读目标里与文件有关的几类；规则与产品互相引用，一起读。 */
        private Set<ConfigSection> sections() {
            Set<ConfigSection> out = ConfigSection.of(file);
            if (out.isEmpty()) {
                throw ApiException.badRequest("CONFIG_FILE_INVALID", "empty");
            }
            return out;
        }

        // ---------------------------------------------------------------- 各类配置

        private void organization(ConfigFile now) {
            Map<String, CustomerItem> customers = index(now.customers(), CustomerItem::code);
            for (CustomerItem c : list(file.customers())) {
                SaveCustomerRequest r = new SaveCustomerRequest(c.code(), c.name(), c.status());
                item("CUSTOMER", c.code(), c.name(), customers.get(c.code()), c, () -> valid(r),
                        () -> organization.createCustomer(r), () -> organization.updateCustomer(c.code(), r));
            }
            Map<String, ProjectItem> projects = index(now.projects(), ProjectItem::code);
            for (ProjectItem p : list(file.projects())) {
                SaveProjectRequest r = new SaveProjectRequest(p.code(), p.name(), p.customerCode(), p.status());
                item("PROJECT", p.code(), p.name(), projects.get(p.code()), p, () -> valid(r),
                        () -> organization.createProject(r), () -> organization.updateProject(p.code(), r));
            }
            Map<String, SiteItem> sites = index(now.sites(), SiteItem::code);
            for (SiteItem s : list(file.sites())) {
                SaveSiteRequest r = new SaveSiteRequest(s.code(), s.name(), s.projectCode(), s.timezone(), s.status());
                item("SITE", s.code(), s.name(), sites.get(s.code()), s, () -> valid(r),
                        () -> organization.createSite(r), () -> organization.updateSite(s.code(), r));
            }
            Map<String, AssetItem> assets = index(now.assets(), AssetItem::code);
            for (AssetItem a : parentsFirst(list(file.assets()))) {
                SaveAssetRequest r = new SaveAssetRequest(a.code(), a.name(), a.siteCode(), a.parentCode(), a.type(),
                        a.status());
                item("ASSET", a.code(), a.name(), assets.get(a.code()), a, () -> valid(r),
                        () -> organization.createAsset(r), () -> organization.updateAsset(a.code(), r));
            }
        }

        /** 上级排在下级前面；成环的排在最后，由组织服务报「上级不存在」。 */
        private List<AssetItem> parentsFirst(List<AssetItem> items) {
            Map<String, AssetItem> byCode = index(items, AssetItem::code);
            return items.stream().sorted(Comparator.comparingInt(a -> {
                int depth = 0;
                for (AssetItem p = a; p != null && p.parentCode() != null && depth < 100; depth++) {
                    p = byCode.get(p.parentCode());
                }
                return depth;
            })).toList();
        }

        private void roles(ConfigFile now) {
            Map<String, RoleItem> current = index(now.roles(), RoleItem::roleKey);
            for (RoleItem raw : list(file.roles())) {
                Set<String> permissions = raw.permissions() == null ? Set.of()
                        : raw.permissions().stream().filter(Objects::nonNull).collect(Collectors.toSet());
                RoleItem r = new RoleItem(raw.roleKey(), raw.name(), raw.scopes(), raw.status(),
                        permissions.stream().sorted().toList());
                RoleInput input = new RoleInput(r.roleKey(), r.name(), r.scopes(), r.status(), permissions);
                item("ROLE", r.roleKey(), r.name(), current.get(r.roleKey()), r, () -> { }, () -> {
                    authorization.createRole(actor, input);
                    if (!"ACTIVE".equals(r.status())) {
                        authorization.updateRole(actor, r.roleKey(), input);
                    }
                }, () -> authorization.updateRole(actor, r.roleKey(), input));
            }
        }

        /** 产品先按 Key 对应，再按名称：恰好一个同名且没被别的 Key 占去的就算同一个。 */
        private void products(ConfigFile now) {
            Map<String, ProductItem> byKey = index(now.products(), ProductItem::productKey);
            Map<String, List<ProductItem>> byName = list(now.products()).stream()
                    .collect(Collectors.groupingBy(ProductItem::name));
            Set<String> claimed = list(file.products()).stream().map(ProductItem::productKey)
                    .filter(k -> k != null && byKey.containsKey(k)).collect(Collectors.toCollection(HashSet::new));
            Set<String> inFile = new HashSet<>();
            for (ProductItem p : list(file.products())) {
                if (p.productKey() != null && !inFile.add(p.productKey())) {
                    // 第一份照常导入，只有重复的这一份有问题，不影响引用它的规则
                    problem("PRODUCT", p.productKey(), p.name(),
                            ApiException.conflict("CONFIG_DUPLICATE", null, p.productKey()));
                    continue;
                }
                ProductItem current = p.productKey() == null ? null : byKey.get(p.productKey());
                if (current == null) {
                    List<ProductItem> same = byName.getOrDefault(p.name() == null ? "" : p.name(), List.of()).stream()
                            .filter(c -> !claimed.contains(c.productKey())).toList();
                    if (same.size() > 1) {
                        failedProducts.add(p.productKey());
                        problem("PRODUCT", p.productKey(), p.name(),
                                ApiException.conflict("CONFIG_AMBIGUOUS", null, p.name()));
                        continue;
                    }
                    if (!same.isEmpty()) {
                        current = same.getFirst();
                        claimed.add(current.productKey());
                    }
                }
                product(p, current);
            }
        }

        private void product(ProductItem p, ProductItem current) {
            boolean keep = p.productKey() != null && PRODUCT_KEY.matcher(p.productKey()).matches()
                    && !takenKeys.contains(p.productKey());
            SaveProductRequest r = new SaveProductRequest(p.name(), blankToNull(p.description()), p.codec(),
                    p.nodeType(), p.httpOfflineMinutes(), p.protocol());
            // 目标里多出来的属性与服务保留，因此只看文件里的是否都一样
            boolean same = current != null && Objects.equals(current.name(), p.name())
                    && Objects.equals(blankToNull(current.description()), blankToNull(p.description()))
                    && (p.codec() == null || p.codec().equals(current.codec()))
                    && (p.nodeType() == null || p.nodeType().equals(current.nodeType()))
                    && (p.httpOfflineMinutes() == null
                            || p.httpOfflineMinutes().equals(current.httpOfflineMinutes()))
                    && (p.protocol() == null || p.protocol().equals(current.protocol()))
                    && texts(current.properties()).containsAll(texts(p.properties()))
                    && texts(current.services()).containsAll(texts(p.services()))
                    && texts(current.modbusPoints()).containsAll(texts(p.modbusPoints()))
                    && texts(current.opcuaPoints()).containsAll(texts(p.opcuaPoints()));
            String[] key = {current == null ? null : current.productKey()};
            List<LocalizedMessage> notes = new ArrayList<>();
            if (current == null && !keep && p.productKey() != null) {
                notes.add(LocalizedMessage.of("message.config.productKeyChanged", p.productKey()));
            }
            Action action = item("PRODUCT", p.productKey(), p.name(), current, same, () -> valid(r), () -> {
                key[0] = (keep ? products.create(p.productKey(), r) : products.create(r)).productKey();
                model(key[0], p, Set.of());
            }, () -> {
                products.update(key[0], r);
                model(key[0], p, current.services().stream().map(ServiceRequest::identifier)
                        .collect(Collectors.toSet()));
            }, notes);
            if (action == Action.PROBLEM) {
                failedProducts.add(p.productKey());
            } else if (p.productKey() != null) {
                productKeys.put(p.productKey(), key[0]);
            }
        }

        /** 写入物模型属性与服务：只新增和更新。 */
        private void model(String key, ProductItem p, Set<String> existingServices) {
            touchedProducts.add(key);
            if (!list(p.properties()).isEmpty()) {
                thingModels.importModel(key, new ThingModelDocument(p.properties()), ImportMode.MERGE);
            }
            for (ServiceRequest s : list(p.services())) {
                if (s.identifier() != null && existingServices.contains(s.identifier())) {
                    services.update(key, s.identifier(), s);
                } else {
                    services.create(key, s);
                }
            }
            if (!list(p.modbusPoints()).isEmpty()) {
                collectors.mergePoints(key, p.modbusPoints());
            }
            if (!list(p.opcuaPoints()).isEmpty()) {
                opcua.mergePoints(key, p.opcuaPoints());
            }
        }

        private void rules(ConfigFile now) {
            Map<String, List<RuleItem>> current = list(now.alarmRules()).stream()
                    .collect(Collectors.groupingBy(r -> r.productKey() + '\n' + r.name()));
            for (RuleItem raw : list(file.alarmRules())) {
                String key = targetKey(raw.productKey());
                // 存库前会去掉首尾空格，这里先去掉才认得出是同一条
                String name = strip(raw.name());
                RuleItem r = new RuleItem(name, key, raw.type(), raw.severity(), raw.projectCode(),
                        raw.siteCode(), raw.params(), blankToNull(raw.description()), null);
                List<RuleItem> same = current.getOrDefault(key + '\n' + name, List.of());
                if (same.size() > 1) {
                    problem("ALARM_RULE", null, name, ApiException.conflict("CONFIG_AMBIGUOUS", null, name));
                    continue;
                }
                RuleItem old = same.isEmpty() ? null : new RuleItem(same.getFirst().name(), key,
                        same.getFirst().type(), same.getFirst().severity(), same.getFirst().projectCode(),
                        same.getFirst().siteCode(), same.getFirst().params(), same.getFirst().description(), null);
                boolean enabled = enableRules && Boolean.TRUE.equals(raw.enabled());
                // 产品 Key 参与去重键：不同产品下可以有同名规则
                List<LocalizedMessage> notes = new ArrayList<>();
                item("ALARM_RULE", null, name, key, old, same(old, r), () -> requireProduct(raw.productKey()), () -> {
                    rules.create(actor, request(r, null, enabled));
                    if (!enabled) {
                        notes.add(LocalizedMessage.of("message.config.ruleDisabled"));
                    }
                }, () -> {
                            AlarmRuleEntity e = ruleMapper.selectOne(new LambdaQueryWrapper<AlarmRuleEntity>()
                                    .eq(AlarmRuleEntity::getProductId, products.require(key).getId())
                                    .eq(AlarmRuleEntity::getName, r.name()));
                            // 启停状态与另填邮箱保留目标里的
                            rules.update(actor, e.getId(), request(r, e.getExtraEmails(), null));
                        }, notes);
            }
        }

        private SaveRuleRequest request(RuleItem r, List<String> emails, Boolean enabled) {
            return new SaveRuleRequest(r.name(), r.type(), r.severity(), r.productKey(), null, r.projectCode(), null,
                    r.siteCode(), r.params(), emails, r.description(), enabled);
        }

        private void dashboards(ConfigFile now) {
            Map<String, DashboardItem> current = index(now.dashboards(), DashboardItem::name);
            for (DashboardItem raw : list(file.dashboards())) {
                JsonNode layout = withTargetKeys(raw.layout());
                DashboardItem d = new DashboardItem(strip(raw.name()), blankToNull(raw.description()),
                        raw.projectCode(), raw.siteCode(), layout);
                ScopeRequest scope = scope(d.projectCode(), d.siteCode());
                List<LocalizedMessage> notes = new ArrayList<>();
                item("DASHBOARD", null, d.name(), null, current.get(d.name()), same(current.get(d.name()), d),
                        () -> requireProducts(raw.layout()), () -> {
                            dashboards.create(actor,
                                    new CreateDashboardRequest(d.name(), d.description(), scope, layout));
                            missingReferences(layout, notes);
                        }, () -> {
                            Dashboard e = dashboardMapper.selectOne(new LambdaQueryWrapper<Dashboard>()
                                    .eq(Dashboard::getName, d.name()));
                            dashboards.update(actor, e.getId(), new UpdateDashboardRequest(d.name(), d.description(),
                                    scope, layout, e.getVersion()));
                            missingReferences(layout, notes);
                        }, notes);
            }
        }

        private void reports(ConfigFile now) {
            Map<String, ReportItem> current = index(now.reportSchedules(), ReportItem::name);
            for (ReportItem raw : list(file.reportSchedules())) {
                ReportItem r = new ReportItem(strip(raw.name()), blankToNull(raw.description()), raw.type(),
                        raw.projectCode(), raw.siteCode(), withTargetKeys(raw.params()), raw.frequency(),
                        raw.weekday(), raw.sendTime(), raw.timezone());
                ScopeRequest scope = scope(r.projectCode(), r.siteCode());
                List<LocalizedMessage> notes = new ArrayList<>();
                item("REPORT_SCHEDULE", null, r.name(), null, current.get(r.name()), same(current.get(r.name()), r),
                        () -> requireProducts(raw.params()), () -> {
                            reports.create(actor, new CreateReportRequest(r.name(), r.description(), r.type(),
                                    r.params(), scope, r.frequency(), r.weekday(), r.sendTime(), r.timezone(),
                                    List.of(), List.of(), false));
                            notes.add(LocalizedMessage.of("message.config.reportDisabled"));
                        }, () -> {
                            long id = reportMapper.selectOne(new LambdaQueryWrapper<ReportSchedule>()
                                    .eq(ReportSchedule::getName, r.name())).getId();
                            ScheduleView old = reports.get(id);
                            // 收件人与启停状态保留目标里的；已停用的用户本来就收不到，报表服务也不接受，去掉并说明
                            List<String> recipients = activeUsers(old.recipients().stream().map(UserRef::username)
                                    .toList());
                            reports.update(actor, id, new UpdateReportRequest(r.name(), r.description(), r.type(),
                                    r.params(), scope, r.frequency(), r.weekday(), r.sendTime(), r.timezone(),
                                    recipients, old.extraEmails(), null, old.version()));
                            notes.add(LocalizedMessage.of("message.config.reportOwner", actor.username()));
                            if (recipients.size() < old.recipients().size()) {
                                notes.add(LocalizedMessage.of("message.config.recipientsRemoved",
                                        old.recipients().size() - recipients.size()));
                            }
                        }, notes);
            }
        }

        // ---------------------------------------------------------------- 引用

        /** 文件里的产品 Key 换成目标里的；文件没带这个产品时原样返回（目标里可能本来就有）。 */
        private String targetKey(String key) {
            return key == null ? null : productKeys.getOrDefault(key, key);
        }

        private void requireProduct(String fileKey) {
            if (failedProducts.contains(fileKey)) {
                throw ApiException.conflict("CONFIG_DEPENDENCY_FAILED", null, fileKey);
            }
        }

        /** 布局或参数里的 productKey 字段逐个替换，返回新的对象。 */
        private JsonNode withTargetKeys(JsonNode node) {
            if (node == null || node.isNull()) {
                return null;
            }
            JsonNode copy = node.deepCopy();
            replaceKeys(copy);
            return copy;
        }

        private void replaceKeys(JsonNode node) {
            if (node instanceof ObjectNode o && o.path("productKey").isTextual()) {
                o.set("productKey", TextNode.valueOf(targetKey(o.path("productKey").asText())));
            }
            node.forEach(this::replaceKeys);
        }

        /** 布局或参数里引用的产品有没导入成功的，这一项也不导入。 */
        private void requireProducts(JsonNode node) {
            if (node != null) {
                node.findValuesAsText("productKey").forEach(this::requireProduct);
            }
        }

        /** 布局已通过校验并写入之后调用：说明有几个组件引用了目标里不存在的设备或产品。 */
        private void missingReferences(JsonNode layout, List<LocalizedMessage> notes) {
            if (layout == null) {
                return;
            }
            int missingDevices = 0;
            int missingProducts = 0;
            for (JsonNode w : layout.path("widgets")) {
                Set<String> keys = new HashSet<>(w.findValuesAsText("deviceKey"));
                w.findValues("deviceKeys").forEach(a -> a.forEach(k -> keys.add(k.asText())));
                if (!keys.isEmpty() && devices.selectCount(new LambdaQueryWrapper<Device>()
                        .in(Device::getDeviceKey, keys)) < keys.size()) {
                    missingDevices++;
                }
                Set<String> products = new HashSet<>(w.findValuesAsText("productKey"));
                if (!products.isEmpty() && productMapper.selectCount(new LambdaQueryWrapper<Product>()
                        .in(Product::getProductKey, products)) < products.size()) {
                    missingProducts++;
                }
            }
            if (missingDevices > 0) {
                notes.add(LocalizedMessage.of("message.config.devicesMissing", missingDevices));
            }
            if (missingProducts > 0) {
                notes.add(LocalizedMessage.of("message.config.productsMissing", missingProducts));
            }
        }

        private List<String> activeUsers(List<String> usernames) {
            if (usernames.isEmpty()) {
                return List.of();
            }
            Set<String> active = users.selectList(new LambdaQueryWrapper<AppUser>()
                    .eq(AppUser::getTenantId, TenantContext.require()).eq(AppUser::getStatus, AppUser.ACTIVE)
                    .in(AppUser::getUsername, usernames)).stream().map(AppUser::getUsername)
                    .collect(Collectors.toSet());
            return usernames.stream().filter(active::contains).toList();
        }

        // ---------------------------------------------------------------- 逐项执行

        private void item(String type, String key, String name, Object current, Object wanted, Runnable check,
                          Runnable create, Runnable update) {
            item(type, key, name, null, current, same(current, wanted), check, create, update, List.of());
        }

        private Action item(String type, String key, String name, Object current, boolean same, Runnable check,
                            Runnable create, Runnable update, List<LocalizedMessage> notes) {
            return item(type, key, name, null, current, same, check, create, update, notes);
        }

        /**
         * 处理一项并记下结果。
         *
         * @param group   名称只在这个范围内唯一时的范围（规则的产品 Key），可空
         * @param current 目标里对应的一项，没有为 null
         * @param same    内容是否已经一样
         * @param check   写入前的检查，抛异常即「有问题」
         * @param notes   需要留意的事，可在写入过程中填；只在新建或更新时带出
         */
        private Action item(String type, String key, String name, String group, Object current, boolean same,
                            Runnable check, Runnable create, Runnable update, List<LocalizedMessage> notes) {
            if (!seen.add(type + '\n' + group + '\n' + (key == null ? name : key))) {
                return problem(type, key, name, ApiException.conflict("CONFIG_DUPLICATE", null,
                        key == null ? name : key));
            }
            Action action = current == null ? Action.CREATE : same ? Action.UNCHANGED
                    : mode == Mode.KEEP ? Action.SKIP : Action.UPDATE;
            if (action == Action.CREATE || action == Action.UPDATE) {
                try {
                    savepoint.executeWithoutResult(status -> {
                        check.run();
                        (action == Action.CREATE ? create : update).run();
                    });
                } catch (ApiException | ItemErrorsException | ConstraintViolationException | DateTimeException
                         | DataIntegrityViolationException e) {
                    // 保存点已退回，但本事务的一级缓存还留着退回前读到的行
                    session.clearCache();
                    return problem(type, key, name, e);
                }
            }
            if (action == Action.UPDATE) {
                trace.append(text(current));
            }
            return add(new Item(type, key, name, action, null, List.of(),
                    action == Action.CREATE || action == Action.UPDATE ? List.copyOf(notes) : List.of()));
        }

        private Action problem(String type, String key, String name, RuntimeException e) {
            String code;
            List<Problem> problems;
            switch (e) {
                case ApiException a -> {
                    code = a.code();
                    problems = a.joinedMessages().isEmpty()
                            ? List.of(new Problem(null, LocalizedMessage.of(a.messageKey(), a.args())))
                            : a.joinedMessages().stream().map(m -> new Problem(null, m)).toList();
                }
                case ItemErrorsException i -> {
                    code = i.code();
                    problems = i.errors().stream().map(x -> new Problem(x.identifier(), x.message())).toList();
                }
                case ConstraintViolationException c -> {
                    code = "INVALID_REQUEST";
                    // 注解里写的是 {validation.xxx}，去掉括号就是目录键，留到输出时再按语言取文字
                    problems = c.getConstraintViolations().stream()
                            .map(v -> new Problem(v.getPropertyPath().toString(), LocalizedMessage.of(
                                    v.getMessageTemplate().replaceAll("[{}]", ""))))
                            .sorted(Comparator.comparing(Problem::field)).toList();
                }
                case DateTimeException d -> {
                    code = "INVALID_TIMEZONE";
                    problems = List.of(new Problem(null, LocalizedMessage.of("message.config.timezone")));
                }
                default -> {
                    log.warn("Config import item rejected by database: type={} cause={}", type,
                            e.getClass().getSimpleName());
                    code = "CONFLICT";
                    problems = List.of(new Problem(null, LocalizedMessage.of("error.CONFLICT.integrity")));
                }
            }
            return add(new Item(type, key, name, Action.PROBLEM, code,
                    problems.stream().limit(MAX_PROBLEMS).toList(), List.of()));
        }

        private Action add(Item item) {
            items.add(item);
            trace.append(item);
            return item.action();
        }

        ImportResult result(boolean applied) {
            Map<Action, Integer> counts = new EnumMap<>(Action.class);
            for (Action a : Action.values()) {
                counts.put(a, 0);
            }
            items.forEach(i -> counts.merge(i.action(), 1, Integer::sum));
            return new ImportResult(applied, sha256(trace.toString()),
                    file.source() == null ? null : file.source().tenant(), file.exportedAt(), counts, items);
        }

        private void valid(Object request) {
            Set<ConstraintViolation<Object>> violations = validator.validate(request);
            if (!violations.isEmpty()) {
                throw new ConstraintViolationException(violations);
            }
        }

        private Set<String> texts(List<?> values) {
            return list(values).stream().map(v -> canonical(json.valueToTree(v))).collect(Collectors.toSet());
        }

        /** 内容是否一样：比较规范化后的文本。 */
        private boolean same(Object current, Object wanted) {
            return current != null
                    && canonical(json.valueToTree(current)).equals(canonical(json.valueToTree(wanted)));
        }

        private String text(Object value) {
            try {
                return json.writeValueAsString(value);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }

        private <T> Map<String, T> index(List<T> rows, Function<T, String> key) {
            Map<String, T> out = new LinkedHashMap<>();
            list(rows).forEach(r -> out.put(key.apply(r), r));
            return out;
        }
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
