package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.AlarmRuleDtos.RuleView;
import dev.conduit.server.alarm.AlarmRuleDtos.SaveRuleRequest;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.batch.BatchAccess;
import dev.conduit.server.organization.Project;
import dev.conduit.server.organization.ProjectMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 告警规则的增删改查（V0.5-B spec 3.1、8）。规则属于一个产品，可限定到一个项目或站点；规则运行时经
 * {@link AlarmRuleCache} 读取，修改到各实例生效最长约 10 秒。
 *
 * <p><b>权限</b>（enforce 授权模式）：读 {@code alarm.read}、写 {@code rule.manage}。全产品规则（不限范围）的写操作要求租户级持有，
 * 限定项目 / 站点的要求在该范围持有，越界一律 404。列表只含「规则范围与调用者 alarm.read 范围有交集」的规则：全产品规则对任何有
 * alarm.read 的人可见。shadow 模式按旧路径矩阵（租户管理员可管，只读可看），本类只按租户过滤。
 *
 * <p><b>校验顺序</b>：字段 400 {@code INVALID_REQUEST} / {@code INVALID_EMAIL} → 产品 404 → 项目 / 站点不存在或无权 404 →
 * 属性不存在或类型不符 400 {@code RULE_PROPERTY_INVALID} → 参数 400 {@code INVALID_RULE_PARAMS} / {@code UNKNOWN_FIELD} →
 * 数量超限 409 {@code TOO_MANY_RULES}（事务内锁租户行串行化，守住上限）。
 *
 * <p>每次写操作记一行 INFO（规则 id、租户、类型、操作人），不记邮箱。
 */
@Service
public class AlarmRuleService {

    private static final Logger log = LoggerFactory.getLogger(AlarmRuleService.class);

    /** 查看规则与告警。 */
    public static final String READ = "alarm.read";
    /** 创建、修改、启停、删除规则。 */
    public static final String MANAGE = "rule.manage";
    /** 每租户规则上限。 */
    static final int MAX_PER_TENANT = 200;
    /** 每产品规则上限。 */
    static final int MAX_PER_PRODUCT = 50;
    /** 另填邮箱个数上限。 */
    static final int MAX_EMAILS = 10;
    static final int MAX_NAME = 64;
    static final int MAX_DESCRIPTION = 256;
    static final int MAX_EMAIL_LENGTH = 254;
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@,;<>]+@[^\\s@,;<>]+\\.[^\\s@,;<>]+$");

    private final AlarmRuleMapper rules;
    private final AlarmMapper alarms;
    private final ProductService productService;
    private final ProductMapper products;
    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final ThingModelCache thingModels;
    private final TenantMapper tenants;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    public AlarmRuleService(AlarmRuleMapper rules, AlarmMapper alarms, ProductService productService,
                            ProductMapper products, ProjectMapper projects, SiteMapper sites,
                            ThingModelCache thingModels, TenantMapper tenants, TransactionTemplate tx,
                            ObjectMapper json, Clock clock) {
        this.rules = rules;
        this.alarms = alarms;
        this.productService = productService;
        this.products = products;
        this.projects = projects;
        this.sites = sites;
        this.thingModels = thingModels;
        this.tenants = tenants;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
    }

    /** 校验后的字段。 */
    private record Fields(String name, RuleType type, Severity severity, List<String> emails, String description) {
    }

    /** 解析后的规则范围：项目与站点至多一个非空。 */
    private record Scope(Long projectId, Long siteId) {
    }

    /** 创建规则，返回视图。错误码见类注释。 */
    public RuleView create(AuthPrincipal actor, SaveRuleRequest r) {
        Fields f = fields(r, null);
        Product product = productService.require(requireText(r.productKey(), "产品不能为空"));
        Scope scope = resolveScope(r);
        RuleParams params = validateParams(f.type(), product.getProductKey(), r.params());
        long tenant = TenantContext.require();
        AlarmRuleEntity e = new AlarmRuleEntity();
        e.setTenantId(tenant);
        e.setProductId(product.getId());
        apply(e, f, scope, params, r.enabled() == null || r.enabled());
        e.setType(f.type().name());
        e.setVersion(1L);
        e.setCreatedByName(actor.username());
        OffsetDateTime now = OffsetDateTime.now(clock);
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        tx.executeWithoutResult(status -> {
            tenants.lockById(tenant);
            Long total = rules.selectCount(new LambdaQueryWrapper<AlarmRuleEntity>());
            if (total != null && total >= MAX_PER_TENANT) {
                throw tooMany("本租户规则已达 " + MAX_PER_TENANT + " 条");
            }
            Long onProduct = rules.selectCount(new LambdaQueryWrapper<AlarmRuleEntity>()
                    .eq(AlarmRuleEntity::getProductId, product.getId()));
            if (onProduct != null && onProduct >= MAX_PER_PRODUCT) {
                throw tooMany("该产品的规则已达 " + MAX_PER_PRODUCT + " 条");
            }
            rules.insert(e);
        });
        log.info("Alarm rule created: id={} tenant={} type={} user={}", e.getId(), tenant, f.type(), actor.username());
        return view(rules.selectById(e.getId()));
    }

    /**
     * 分页列出调用者可见的规则，按 id 倒序。
     *
     * @param productKey 可选，按产品筛选
     * @param type       可选，按类型筛选；非法值 400
     */
    public PageView<RuleView> list(String productKey, String type, int page, int size) {
        RuleType typeFilter = type == null || type.isBlank() ? null : parseType(type);
        LambdaQueryWrapper<AlarmRuleEntity> q = new LambdaQueryWrapper<AlarmRuleEntity>()
                .eq(typeFilter != null, AlarmRuleEntity::getType, typeFilter == null ? null : typeFilter.name())
                .orderByDesc(AlarmRuleEntity::getId);
        if (productKey != null && !productKey.isBlank()) {
            Product p = products.selectOne(new LambdaQueryWrapper<Product>().eq(Product::getProductKey, productKey));
            if (p == null) {
                return new PageView<>(List.of(), 0, page, size);
            }
            q.eq(AlarmRuleEntity::getProductId, p.getId());
        }
        Page<AlarmRuleEntity> result = rules.selectPage(new Page<>(page, size), visible(q));
        return new PageView<>(views(result.getRecords()), result.getTotal(), page, size);
    }

    /** 规则详情；不存在、其他租户或不在调用者 alarm.read 范围内一律 404。 */
    public RuleView get(long id) {
        return view(require(id, READ));
    }

    /**
     * 全量修改（{@code version} 加一）。产品与类型不可修改（请求中给出时须与原值相同）；范围可改，新旧范围都须在调用者
     * rule.manage 范围内。并发修改同一规则时后到者 409 {@code RULE_VERSION_CONFLICT}。
     */
    public RuleView update(AuthPrincipal actor, long id, SaveRuleRequest r) {
        AlarmRuleEntity old = require(id, MANAGE);
        Fields f = fields(r, RuleType.valueOf(old.getType()));
        Product product = products.selectById(old.getProductId());
        if (r.productKey() != null && !r.productKey().equals(product.getProductKey())) {
            throw ApiException.legacyBadRequest("规则所属产品不可修改");
        }
        Scope scope = resolveScope(r);
        RuleParams params = validateParams(f.type(), product.getProductKey(), r.params());
        AlarmRuleEntity e = new AlarmRuleEntity();
        e.setId(old.getId());
        apply(e, f, scope, params, r.enabled() == null ? Boolean.TRUE.equals(old.getEnabled()) : r.enabled());
        e.setVersion(old.getVersion() + 1);
        e.setUpdatedAt(OffsetDateTime.now(clock));
        int n = rules.update(e, new LambdaUpdateWrapper<AlarmRuleEntity>()
                .eq(AlarmRuleEntity::getId, old.getId()).eq(AlarmRuleEntity::getVersion, old.getVersion()));
        if (n == 0) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "规则已被他人修改，请刷新后重试", "RULE_VERSION_CONFLICT");
        }
        log.info("Alarm rule updated: id={} tenant={} type={} user={}", id, old.getTenantId(), f.type(),
                actor.username());
        return view(rules.selectById(id));
    }

    /** 启用或停用；状态已是目标值时不改（版本不变）。 */
    public RuleView setEnabled(AuthPrincipal actor, long id, boolean enabled) {
        AlarmRuleEntity old = require(id, MANAGE);
        if (Boolean.TRUE.equals(old.getEnabled()) != enabled) {
            int n = rules.update(null, new LambdaUpdateWrapper<AlarmRuleEntity>()
                    .eq(AlarmRuleEntity::getId, id)
                    .set(AlarmRuleEntity::getEnabled, enabled)
                    .set(AlarmRuleEntity::getUpdatedAt, OffsetDateTime.now(clock))
                    .setSql("version = version + 1"));
            if (n == 0) {
                // 读到之后规则被并发删除
                throw ApiException.legacyNotFound("规则不存在");
            }
            log.info("Alarm rule {}: id={} tenant={} type={} user={}", enabled ? "enabled" : "disabled", id,
                    old.getTenantId(), old.getType(), actor.username());
        }
        AlarmRuleEntity latest = rules.selectById(id);
        if (latest == null) {
            throw ApiException.legacyNotFound("规则不存在");
        }
        return view(latest);
    }

    /** 删除规则；其已有告警保留，规则引用置空（外键 on delete set null）。 */
    public void delete(AuthPrincipal actor, long id) {
        AlarmRuleEntity old = require(id, MANAGE);
        rules.deleteById(id);
        log.info("Alarm rule deleted: id={} tenant={} type={} user={}", id, old.getTenantId(), old.getType(),
                actor.username());
    }

    // ---- 校验 ----

    /** 字段格式校验；existingType 非空表示修改（请求里的类型可省略，给出则须相同）。 */
    private Fields fields(SaveRuleRequest r, RuleType existingType) {
        if (r == null) {
            throw invalidRequest("请求体不能为空");
        }
        String name = r.name() == null ? "" : r.name().strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > MAX_NAME) {
            throw invalidRequest("名称须为 1～" + MAX_NAME + " 个字符");
        }
        RuleType type = r.type() == null && existingType != null ? existingType : parseType(r.type());
        if (existingType != null && type != existingType) {
            throw invalidRequest("规则类型不可修改");
        }
        Severity severity;
        try {
            severity = Severity.valueOf(r.severity() == null ? "" : r.severity());
        } catch (IllegalArgumentException e) {
            throw invalidRequest("级别只能是 CRITICAL、MAJOR、MINOR");
        }
        String description = r.description() == null || r.description().isBlank() ? null : r.description().strip();
        if (description != null && description.codePointCount(0, description.length()) > MAX_DESCRIPTION) {
            throw invalidRequest("说明不能超过 " + MAX_DESCRIPTION + " 个字符");
        }
        return new Fields(name, type, severity, emails(r.extraEmails()), description);
    }

    /** 邮箱：去空白与大小写重复；个数 ≤ 10、长度 ≤ 254、格式合法，否则 400 INVALID_EMAIL / INVALID_REQUEST。 */
    private static List<String> emails(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > MAX_EMAILS) {
            throw invalidRequest("另填邮箱最多 " + MAX_EMAILS + " 个");
        }
        Map<String, String> unique = new LinkedHashMap<>();
        for (String e : raw) {
            String v = e == null ? "" : e.strip();
            if (v.isEmpty() || v.length() > MAX_EMAIL_LENGTH || !EMAIL.matcher(v).matches()) {
                throw ApiException.legacy(HttpStatus.BAD_REQUEST, "邮箱格式不正确", "INVALID_EMAIL");
            }
            unique.putIfAbsent(v.toLowerCase(java.util.Locale.ROOT), v);
        }
        return List.copyOf(unique.values());
    }

    private static RuleType parseType(String type) {
        try {
            return RuleType.valueOf(type == null ? "" : type);
        } catch (IllegalArgumentException e) {
            throw invalidRequest("规则类型只能是 THRESHOLD、OFFLINE、DAILY");
        }
    }

    private static String requireText(String v, String message) {
        if (v == null || v.isBlank()) {
            throw invalidRequest(message);
        }
        return v;
    }

    /**
     * 解析范围并检查调用者 rule.manage 覆盖它：项目 / 站点不存在或不在 rule.manage 范围内、全产品规则但非租户级持有，一律 404。
     * 项目与站点至多一个；同一对象的 id 与编码只能填一个。
     */
    private Scope resolveScope(SaveRuleRequest r) {
        boolean project = r.projectId() != null || r.projectCode() != null;
        boolean site = r.siteId() != null || r.siteCode() != null;
        if (project && site) {
            throw invalidRequest("项目与站点至多选一个");
        }
        if ((r.projectId() != null && r.projectCode() != null) || (r.siteId() != null && r.siteCode() != null)) {
            throw invalidRequest("同一范围对象的 id 与编码只能填一个");
        }
        if (project) {
            Project p = projects.selectOne(new LambdaQueryWrapper<Project>()
                    .eq(r.projectId() != null, Project::getId, r.projectId())
                    .eq(r.projectCode() != null, Project::getCode, r.projectCode()));
            if (p == null || !BatchAccess.allows(MANAGE, p.getId(), null)) {
                throw ApiException.legacyNotFound("项目不存在");
            }
            return new Scope(p.getId(), null);
        }
        if (site) {
            Site s = sites.selectOne(new LambdaQueryWrapper<Site>()
                    .eq(r.siteId() != null, Site::getId, r.siteId())
                    .eq(r.siteCode() != null, Site::getCode, r.siteCode()));
            if (s == null || !BatchAccess.allows(MANAGE, s.getProjectId(), s.getId())) {
                throw ApiException.legacyNotFound("站点不存在");
            }
            return new Scope(null, s.getId());
        }
        if (!BatchAccess.allows(MANAGE, null, null)) {
            throw ApiException.legacyNotFound("无权创建覆盖该产品全部设备的规则");
        }
        return new Scope(null, null);
    }

    /**
     * 先按结构校验参数，再核对引用的属性：必须在产品物模型中（否则 RULE_PROPERTY_INVALID），类型须适用于该规则类型
     * （阈值：数值 / 布尔 / 枚举；按日累计：数值），最后按属性类型检查比较符与取值；枚举阈值须是已定义的枚举值。
     */
    private RuleParams validateParams(RuleType type, String productKey, JsonNode params) {
        RuleParams loose = RuleParams.parse(type, params, null);
        String property = loose.property();
        if (property == null) {
            return loose;
        }
        ProductProfile profile = thingModels.find(productKey).orElse(null);
        PropertySpec spec = profile == null ? null : profile.properties().get(property);
        if (spec == null) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "属性不存在于产品物模型: " + property, "RULE_PROPERTY_INVALID");
        }
        DataType dt = spec.dataType();
        boolean numeric = dt == DataType.DOUBLE || dt == DataType.INT;
        if (type == RuleType.DAILY ? !numeric : dt == DataType.TEXT) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "属性类型 " + dt + " 不适用于该规则类型", "RULE_PROPERTY_INVALID");
        }
        RuleParams typed = RuleParams.parse(type, params, dt);
        if (typed instanceof RuleParams.ThresholdParams t && dt == DataType.ENUM
                && !spec.enumLabels().containsKey(t.value().asLong())) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "阈值不是该枚举属性已定义的枚举值",
                    "INVALID_RULE_PARAMS");
        }
        return typed;
    }

    private void apply(AlarmRuleEntity e, Fields f, Scope scope, RuleParams params, boolean enabled) {
        e.setName(f.name());
        e.setSeverity(f.severity().name());
        e.setEnabled(enabled);
        e.setScopeProjectId(scope.projectId());
        e.setScopeSiteId(scope.siteId());
        e.setParams(params.toJson(json));
        e.setExtraEmails(f.emails());
        e.setDescription(f.description());
    }

    private static ApiException invalidRequest(String message) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, message, "INVALID_REQUEST");
    }

    private static ApiException tooMany(String message) {
        return ApiException.legacy(HttpStatus.CONFLICT, message, "TOO_MANY_RULES");
    }

    // ---- 可见性与权限 ----

    /**
     * 取调用者可见的规则；写操作（permission 为 rule.manage）另要求 rule.manage 覆盖规则范围。
     * 不可见或无权一律 404，不泄露规则是否存在。
     */
    private AlarmRuleEntity require(long id, String permission) {
        AlarmRuleEntity e = rules.selectOne(visible(new LambdaQueryWrapper<AlarmRuleEntity>()
                .eq(AlarmRuleEntity::getId, id)));
        if (e == null) {
            throw ApiException.legacyNotFound("规则不存在");
        }
        if (MANAGE.equals(permission)) {
            AuthorizationContext.State auth = AuthorizationContext.current();
            if (auth != null && !canManage(auth, e, siteProjects(List.of(e)))) {
                throw ApiException.legacyNotFound("规则不存在");
            }
        }
        return e;
    }

    /**
     * 给规则查询加上「范围有交集」的可见性条件（enforce 且调用者没有租户级 alarm.read 时）：全产品规则；规则项目在调用者
     * 有权的项目中；规则站点在有权的站点中；规则站点属于有权的项目；规则项目是有权站点所在的项目。shadow 与租户级持有时不加条件。
     */
    private LambdaQueryWrapper<AlarmRuleEntity> visible(LambdaQueryWrapper<AlarmRuleEntity> q) {
        AuthorizationContext.State auth = AuthorizationContext.current();
        if (auth == null || auth.scope().tenantPermission(READ)) {
            return q;
        }
        BatchAccess.Grants grants = BatchAccess.grants(auth.scope(), READ);
        Set<Long> grantedSiteProjects = grants.sites().isEmpty() ? Set.of()
                : unscoped(() -> sites.selectBatchIds(grants.sites())).stream().map(Site::getProjectId)
                .collect(Collectors.toSet());
        long tenant = auth.scope().tenant();
        q.and(w -> {
            w.nested(n -> n.isNull(AlarmRuleEntity::getScopeProjectId).isNull(AlarmRuleEntity::getScopeSiteId));
            if (!grants.projects().isEmpty()) {
                w.or().in(AlarmRuleEntity::getScopeProjectId, grants.projects());
                // 规则限定在有权项目下的某个站点（子查询只含数字 id，拼接安全）
                w.or().inSql(AlarmRuleEntity::getScopeSiteId, "select vs.id from site vs where vs.tenant_id = " + tenant
                        + " and vs.project_id in (" + ids(grants.projects()) + ")");
            }
            if (!grants.sites().isEmpty()) {
                w.or().in(AlarmRuleEntity::getScopeSiteId, grants.sites());
            }
            if (!grantedSiteProjects.isEmpty()) {
                w.or().in(AlarmRuleEntity::getScopeProjectId, grantedSiteProjects);
            }
        });
        return q;
    }

    private static String ids(Collection<Long> ids) {
        return ids.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
    }

    /** 调用者是否在规则范围上持有 rule.manage（站点规则按其所属项目判断，站点已不存在则否）。 */
    private static boolean canManage(AuthorizationContext.State auth, AlarmRuleEntity e, Map<Long, Long> siteProjects) {
        if (e.getScopeSiteId() != null) {
            Long project = siteProjects.get(e.getScopeSiteId());
            return project != null && BatchAccess.allows(auth.scope(), MANAGE, project, e.getScopeSiteId());
        }
        return BatchAccess.allows(auth.scope(), MANAGE, e.getScopeProjectId(), null);
    }

    /** 站点 id → 所属项目 id。读站点本身不受调用者范围限制（只取 id 对应关系，用于权限判断）。 */
    private Map<Long, Long> siteProjects(Collection<AlarmRuleEntity> rows) {
        List<Long> siteIds = rows.stream().map(AlarmRuleEntity::getScopeSiteId).filter(java.util.Objects::nonNull)
                .distinct().toList();
        if (siteIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Long> out = new HashMap<>();
        unscoped(() -> sites.selectBatchIds(siteIds)).forEach(s -> out.put(s.getId(), s.getProjectId()));
        return out;
    }

    /** 暂时移除请求的授权范围执行（查 id 对应关系用），结束后恢复。 */
    static <T> T unscoped(Supplier<T> action) {
        AuthorizationContext.State state = AuthorizationContext.current();
        if (state == null) {
            return action.get();
        }
        AuthorizationContext.clear();
        try {
            return action.get();
        } finally {
            AuthorizationContext.set(state.scope(), state.permission());
        }
    }

    // ---- 视图 ----

    private RuleView view(AlarmRuleEntity e) {
        return views(List.of(e)).getFirst();
    }

    /** 批量组装视图：产品、项目 / 站点编码、活跃告警数各一次批量查询；属性是否缺失按物模型缓存判断。 */
    private List<RuleView> views(List<AlarmRuleEntity> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, Product> productById = products.selectBatchIds(rows.stream().map(AlarmRuleEntity::getProductId)
                .distinct().toList()).stream().collect(Collectors.toMap(Product::getId, p -> p));
        List<Long> projectIds = rows.stream().map(AlarmRuleEntity::getScopeProjectId).filter(java.util.Objects::nonNull)
                .distinct().toList();
        Map<Long, String> projectCodes = projectIds.isEmpty() ? Map.of()
                : unscoped(() -> projects.selectBatchIds(projectIds)).stream()
                .collect(Collectors.toMap(Project::getId, Project::getCode));
        List<Long> siteIds = rows.stream().map(AlarmRuleEntity::getScopeSiteId).filter(java.util.Objects::nonNull)
                .distinct().toList();
        Map<Long, Site> siteById = siteIds.isEmpty() ? Map.of()
                : unscoped(() -> sites.selectBatchIds(siteIds)).stream().collect(Collectors.toMap(Site::getId, s -> s));
        AuthorizationContext.State auth = AuthorizationContext.current();
        // 活跃告警数只数调用者 alarm.read 范围内设备的告警（与告警列表同一设备范围谓词；租户级持有与 shadow 不过滤）
        QueryWrapper<AlarmEntity> countQuery = new QueryWrapper<AlarmEntity>().select("rule_id", "count(*) as n")
                .eq("status", "ACTIVE").in("rule_id", rows.stream().map(AlarmRuleEntity::getId).toList())
                .groupBy("rule_id");
        if (auth != null && !auth.scope().tenantPermission(READ)) {
            // 谓词只含数据库读到的数字 id（见 AuthorizedScope.predicate），拼接安全
            String predicate = auth.scope().predicate("device", "azd", READ);
            countQuery.inSql("device_id", "select azd.id from device azd where azd.tenant_id = " + auth.scope().tenant()
                    + (predicate == null ? "" : " and (" + predicate + ")"));
        }
        Map<Long, Long> activeCounts = new HashMap<>();
        // 写请求（创建 / 修改）以 rule.manage 进入，SQL 范围拦截器按它过滤设备；计数一律按 alarm.read 范围
        BatchAccess.withPermission(READ, () -> alarms.selectMaps(countQuery)).forEach(m ->
                activeCounts.put(((Number) m.get("rule_id")).longValue(), ((Number) m.get("n")).longValue()));
        Map<String, ProductProfile> profiles = new HashMap<>();
        Map<Long, Long> siteProjects = new HashMap<>();
        siteById.forEach((id, s) -> siteProjects.put(id, s.getProjectId()));
        List<RuleView> out = new ArrayList<>(rows.size());
        for (AlarmRuleEntity e : rows) {
            Product product = productById.get(e.getProductId());
            RuleParams params = RuleParams.parse(RuleType.valueOf(e.getType()), e.getParams(), null);
            boolean missing = false;
            if (params.property() != null) {
                ProductProfile profile = profiles.computeIfAbsent(product.getProductKey(),
                        k -> thingModels.find(k).orElse(null));
                missing = profile == null || !profile.properties().containsKey(params.property());
            }
            Set<String> permissions = auth == null ? null : canManage(auth, e, siteProjects) ? Set.of(MANAGE) : Set.of();
            Site site = e.getScopeSiteId() == null ? null : siteById.get(e.getScopeSiteId());
            out.add(new RuleView(e.getId(), e.getName(), e.getType(), e.getSeverity(),
                    Boolean.TRUE.equals(e.getEnabled()), product.getProductKey(), product.getName(),
                    e.getScopeProjectId(),
                    e.getScopeProjectId() == null ? null : projectCodes.get(e.getScopeProjectId()), e.getScopeSiteId(),
                    site == null ? null : site.getCode(), e.getParams(),
                    e.getExtraEmails() == null ? List.of() : e.getExtraEmails(), e.getDescription(), e.getVersion(),
                    missing, activeCounts.getOrDefault(e.getId(), 0L), e.getCreatedByName(), e.getCreatedAt(),
                    e.getUpdatedAt(), permissions));
        }
        return out;
    }
}
