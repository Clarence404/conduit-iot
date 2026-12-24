package dev.conduit.server.dashboard;

import dev.conduit.server.web.Texts;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.dashboard.DashboardDtos.CopyDashboardRequest;
import dev.conduit.server.dashboard.DashboardDtos.CreateDashboardRequest;
import dev.conduit.server.dashboard.DashboardDtos.DashboardView;
import dev.conduit.server.dashboard.DashboardDtos.ScopeRequest;
import dev.conduit.server.dashboard.DashboardDtos.ScopeView;
import dev.conduit.server.dashboard.DashboardDtos.UpdateDashboardRequest;
import dev.conduit.server.organization.Project;
import dev.conduit.server.organization.ProjectMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.TenantMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 仪表盘的增删改查与复制（V0.6-A spec 5.4、5.5）。
 * <p>校验顺序（创建 / 修改）：字段 400 → 范围对象 404 {@code SCOPE_NOT_FOUND}（不存在或无 {@code dashboard.manage}，不区分）
 * → 布局 400（{@link LayoutValidator}）→ 版本 409 {@code DASHBOARD_VERSION_CONFLICT} → 名称重复 409 {@code DASHBOARD_NAME_EXISTS}
 * → 数量 409 {@code TOO_MANY_DASHBOARDS}。修改时仪表盘本身先按旧范围上的 {@code dashboard.manage} 取出（不满足 404），
 * 新范围另须满足，因此修改范围要求新旧两端都可管。
 * <p>范围编码在 {@code dashboard.manage} 上下文中经 Mapper 查询，查到后<b>再</b>调 {@link ScopeAccess#allows}：project 表的
 * SQL 谓词会放行「含有授权站点的项目」，只靠拦截器会让站点管理员建出项目级仪表盘。
 * <p>修改用条件更新 {@code where id = ? and version = ?}，并显式 SET 每一列（含 null）：实体的缺省更新策略跳过 null，
 * 否则范围列与说明无法清空。创建与复制先锁租户行再查名称与计数（每租户 50 个）。
 * <p>创建、修改、删除、复制各记一行 INFO（id、名称、范围、组件数、操作人），从不记录布局。
 */
@Service
public class DashboardService {

    private static final Logger log = LoggerFactory.getLogger(DashboardService.class);

    /** 每租户仪表盘上限。 */
    static final int MAX_PER_TENANT = 50;
    /** 名称最大字符数（按 Unicode 字符计）。 */
    static final int MAX_NAME = 64;
    /** 说明最大字符数。 */
    static final int MAX_DESCRIPTION = 256;
    private static final String SCOPE_TENANT = "TENANT";
    private static final String SCOPE_PROJECT = "PROJECT";
    private static final String SCOPE_SITE = "SITE";
    private static final String JSON_MAPPING = "typeHandler=dev.conduit.server.command.JsonNodeTypeHandler";

    private final DashboardMapper dashboards;
    private final DashboardAccess access;
    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final TenantMapper tenants;
    private final TransactionTemplate tx;
    private final Texts texts;

    public DashboardService(DashboardMapper dashboards, DashboardAccess access, ProjectMapper projects, SiteMapper sites,
                            TenantMapper tenants, TransactionTemplate tx, Texts texts) {
        this.texts = texts;
        this.dashboards = dashboards;
        this.access = access;
        this.projects = projects;
        this.sites = sites;
        this.tenants = tenants;
        this.tx = tx;
    }

    /** 解析后的范围：存库的两列（至多一个非空，都空 = 全租户）。 */
    record Target(Long projectId, Long siteId) {
        static final Target TENANT = new Target(null, null);

        /** 日志用的范围描述。 */
        String describe() {
            return DashboardService.describe(projectId, siteId);
        }
    }

    /** 字段校验后的名称、说明与范围（范围已规范化：{@code type} 必有值）。 */
    record Fields(String name, String description, ScopeRequest scope) {
    }

    /**
     * 分页列出调用者可见的仪表盘，按更新时间倒序。不读布局列，组件数在 SQL 中计算；关键字中的 {@code %}、{@code _}、
     * {@code \} 按字面匹配。
     * enforce 下按 {@code dashboard.read} 在 SQL 中限制范围，没有任何项目 / 站点级持有时直接返回空页。
     *
     * @param keyword 可选，按名称模糊匹配
     */
    public PageView<DashboardView> list(String keyword, int page, int size) {
        LambdaQueryWrapper<Dashboard> q = new LambdaQueryWrapper<Dashboard>()
                .like(keyword != null && !keyword.isBlank(), Dashboard::getName,
                        keyword == null ? null : likeLiteral(keyword.strip()))
                .orderByDesc(Dashboard::getUpdatedAt).orderByDesc(Dashboard::getId);
        if (!access.restrictList(q)) {
            return new PageView<>(List.of(), 0, page, size);
        }
        // 摘要查询不读 layout 列，组件数在 SQL 中计算
        IPage<Dashboard> result = dashboards.selectSummaryPage(new Page<>(page, size), q);
        Scopes scopes = scopes(result.getRecords());
        return new PageView<>(result.getRecords().stream().map(d -> view(d, scopes, false)).toList(),
                result.getTotal(), page, size);
    }

    /** 详情（含布局）；不存在或不在调用者 dashboard.read 范围内一律 404。 */
    public DashboardView get(long id) {
        Dashboard d = requireVisible(id, DashboardAccess.READ);
        return view(d, scopes(List.of(d)), true);
    }

    /**
     * 创建，返回含布局的视图。
     *
     * @throws ApiException 400 字段 / 布局；404 {@code SCOPE_NOT_FOUND}；409 {@code DASHBOARD_NAME_EXISTS} / {@code TOO_MANY_DASHBOARDS}
     */
    public DashboardView create(AuthPrincipal actor, CreateDashboardRequest r) {
        if (r == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty");
        }
        Fields f = fields(r.name(), r.description(), r.scope(), false);
        Target t = resolveScope(f.scope());
        JsonNode layout = r.layout() == null || r.layout().isNull() ? LayoutValidator.emptyLayout()
                : LayoutValidator.validate(r.layout());
        Dashboard d = new Dashboard();
        d.setTenantId(TenantContext.require());
        d.setScopeProjectId(t.projectId());
        d.setScopeSiteId(t.siteId());
        d.setName(f.name());
        d.setDescription(f.description());
        d.setLayout(layout);
        d.setVersion(1);
        d.setCreatedByName(actor.username());
        d.setUpdatedByName(actor.username());
        insertLocked(d, () -> {
            if (dashboards.exists(new LambdaQueryWrapper<Dashboard>().eq(Dashboard::getName, f.name()))) {
                throw nameExists();
            }
            return f.name();
        });
        log.info("Dashboard created: id={} name={} scope={} widgets={} operator={}", d.getId(), d.getName(),
                t.describe(), LayoutValidator.widgetCount(layout), actor.username());
        return get(d.getId(), true);
    }

    /**
     * 修改（整体替换名称、说明、范围与布局），成功后版本加一，返回生效后的视图（只有 dashboard.manage 的身份同样得到视图）。
     *
     * @throws ApiException 400 字段 / 布局；404 仪表盘不可管或 {@code SCOPE_NOT_FOUND}；409 版本冲突（带当前 {@code version}
     *                      与 {@code updatedByName}）或重名
     */
    public DashboardView update(AuthPrincipal actor, long id, UpdateDashboardRequest r) {
        if (r == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty");
        }
        Fields f = fields(r.name(), r.description(), r.scope(), true);
        if (r.expectedVersion() == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "expectedVersionRequired");
        }
        Dashboard old = requireVisible(id, DashboardAccess.MANAGE);
        Target t = resolveScope(f.scope());
        JsonNode layout = LayoutValidator.validate(r.layout());
        if (!Objects.equals(old.getVersion(), r.expectedVersion())) {
            throw versionConflict(old);
        }
        if (dashboards.exists(new LambdaQueryWrapper<Dashboard>().eq(Dashboard::getName, f.name())
                .ne(Dashboard::getId, id))) {
            throw nameExists();
        }
        int n;
        try {
            // 显式 SET 每一列（含 null）：实体缺省的 NOT_NULL 更新策略会跳过 null，范围列与说明就清不掉
            n = dashboards.update(null, new LambdaUpdateWrapper<Dashboard>()
                    .eq(Dashboard::getId, id).eq(Dashboard::getVersion, r.expectedVersion())
                    .set(Dashboard::getName, f.name())
                    .set(Dashboard::getDescription, f.description())
                    .set(Dashboard::getScopeProjectId, t.projectId())
                    .set(Dashboard::getScopeSiteId, t.siteId())
                    .set(Dashboard::getLayout, layout, JSON_MAPPING)
                    .set(Dashboard::getUpdatedByName, actor.username())
                    .setSql("version = version + 1, updated_at = now()"));
        } catch (DuplicateKeyException e) {
            throw translateDuplicate(e);
        }
        if (n == 0) {
            // 读到之后被并发修改或删除
            // 复核权限：并发修改可能把范围移出调用者的管理范围，此时按不存在处理，不暴露更新人
            Dashboard latest = dashboards.selectById(id);
            if (latest == null || !access.allows(latest, DashboardAccess.MANAGE)) {
                throw notFound(id);
            }
            throw versionConflict(latest);
        }
        log.info("Dashboard updated: id={} name={} scope={} widgets={} operator={}", id, f.name(), t.describe(),
                LayoutValidator.widgetCount(layout), actor.username());
        return get(id, true);
    }

    /** 删除；仪表盘不在调用者 dashboard.manage 范围内 404。 */
    public void delete(AuthPrincipal actor, long id) {
        Dashboard d = requireVisible(id, DashboardAccess.MANAGE);
        if (dashboards.deleteById(id) == 0) {
            throw notFound(id);
        }
        log.info("Dashboard deleted: id={} name={} scope={} widgets={} operator={}", id, d.getName(), describe(d),
                LayoutValidator.widgetCount(d.getLayout()), actor.username());
    }

    /**
     * 复制：范围、说明与布局照抄，名称缺省「原名 副本」（重名追加序号）。需对源有 dashboard.read（否则 404）、对目标范围
     * （即源范围）有 dashboard.manage（否则 404 {@code SCOPE_NOT_FOUND}）。
     *
     * @param r 可为 null（空请求体）
     */
    public DashboardView copy(AuthPrincipal actor, long id, CopyDashboardRequest r) {
        String requested = r == null || r.name() == null ? null : name(r.name());
        Dashboard src = requireVisible(id, DashboardAccess.READ);
        if (!access.allows(src, DashboardAccess.MANAGE)) {
            throw scopeNotFound();
        }
        Dashboard d = new Dashboard();
        d.setTenantId(TenantContext.require());
        d.setScopeProjectId(src.getScopeProjectId());
        d.setScopeSiteId(src.getScopeSiteId());
        d.setDescription(src.getDescription());
        d.setLayout(src.getLayout());
        d.setVersion(1);
        d.setCreatedByName(actor.username());
        d.setUpdatedByName(actor.username());
        insertLocked(d, () -> {
            if (requested != null) {
                if (dashboards.exists(new LambdaQueryWrapper<Dashboard>().eq(Dashboard::getName, requested))) {
                    throw nameExists();
                }
                return requested;
            }
            Set<String> taken = dashboards.selectList(new LambdaQueryWrapper<Dashboard>().select(Dashboard::getName))
                    .stream().map(Dashboard::getName).collect(Collectors.toCollection(HashSet::new));
            return copyName(src.getName(), taken, texts.current().get("message.dashboard.copy", ""));
        });
        log.info("Dashboard copied: id={} name={} source={} scope={} widgets={} operator={}", d.getId(), d.getName(),
                id, describe(d), LayoutValidator.widgetCount(d.getLayout()), actor.username());
        return get(d.getId(), true);
    }

    /**
     * 把关键字转成 LIKE 字面量：转义 {@code \}、{@code %}、{@code _}（PostgreSQL LIKE 缺省转义符为反斜杠），
     * 用户输入的通配符不会匹配任意字符。
     */
    static String likeLiteral(String keyword) {
        return keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    /**
     * 复制的默认名称：「原名 副本」，已被占用时依次试「原名 副本 2」「原名 副本 3」…；每次先按 Unicode 字符截断原名，
     * 使结果不超过 64 字。
     *
     * @param base  源仪表盘名称
     * @param taken 本租户已有的名称
     * @param copySuffix 「 副本」/「 copy」（带前导空格，按请求语言）
     */
    static String copyName(String base, Set<String> taken, String copySuffix) {
        for (int n = 1; ; n++) {
            String suffix = n == 1 ? copySuffix : copySuffix + " " + n;
            int room = MAX_NAME - suffix.codePointCount(0, suffix.length());
            String head = base.codePointCount(0, base.length()) <= room ? base
                    : base.substring(0, base.offsetByCodePoints(0, room));
            String candidate = head + suffix;
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
    }

    /**
     * 在租户行锁内确定名称、检查数量上限并插入（名称与数量的检查在锁内串行化）；唯一约束撞上时翻译为 409 重名。
     *
     * @param chooseName 锁内执行：检查名称并返回最终名称（重名时抛 409）
     */
    private void insertLocked(Dashboard d, Supplier<String> chooseName) {
        try {
            tx.executeWithoutResult(status -> {
                tenants.lockById(d.getTenantId());
                d.setName(chooseName.get());
                if (dashboards.countAll() >= MAX_PER_TENANT) {
                    throw ApiException.conflict("TOO_MANY_DASHBOARDS", null, MAX_PER_TENANT);
                }
                dashboards.insert(d);
            });
        } catch (DuplicateKeyException e) {
            throw translateDuplicate(e);
        }
    }

    /**
     * 字段校验（第 1 步）：名称 1～64 字（去首尾空白）、说明 ≤ 256 字（空白视为不给，修改时即清除说明）、范围格式。
     * <p>范围：{@code {"type":"TENANT"}}、{@code {"projectCode"}}（可带 {@code "type":"PROJECT"}）或 {@code {"siteCode"}}
     * （可带 {@code "type":"SITE"}），项目与站点至多一个，{@code type} 与编码须一致。创建时不给范围（或给空对象）= 全租户；
     * 修改时范围必填且不能是空对象（全租户须显式写 {@code {"type":"TENANT"}}），漏传范围不会把仪表盘静默改成全租户。
     *
     * @param scopeRequired 修改为 true
     * @throws ApiException 400；范围格式错误为 {@code INVALID_REQUEST}，带 {@code path}
     */
    static Fields fields(String name, String description, ScopeRequest scope, boolean scopeRequired) {
        String n = name(name);
        String desc = description == null || description.isBlank() ? null : description;
        if (desc != null && desc.codePointCount(0, desc.length()) > MAX_DESCRIPTION) {
            throw ApiException.badRequest("INVALID_REQUEST", "descriptionTooLong", MAX_DESCRIPTION);
        }
        return new Fields(n, desc, scope(scope, scopeRequired));
    }

    /** 范围格式校验与规范化（见 {@link #fields}），返回带 {@code type} 的范围。 */
    private static ScopeRequest scope(ScopeRequest scope, boolean required) {
        String type = scope == null ? null : scope.type();
        String projectCode = scope == null ? null : scope.projectCode();
        String siteCode = scope == null ? null : scope.siteCode();
        if (projectCode != null && siteCode != null) {
            throw invalidScope("scope", ApiException.badRequest("INVALID_REQUEST", "scopeBoth"));
        }
        if (type == null) {
            if (projectCode != null) {
                return new ScopeRequest(SCOPE_PROJECT, projectCode, null);
            }
            if (siteCode != null) {
                return new ScopeRequest(SCOPE_SITE, null, siteCode);
            }
            if (required) {
                throw invalidScope("scope", ApiException.badRequest("INVALID_REQUEST", "scopeRequired", "{\"type\":\"TENANT\"}"));
            }
            return new ScopeRequest(SCOPE_TENANT, null, null);
        }
        boolean consistent = switch (type) {
            case SCOPE_TENANT -> projectCode == null && siteCode == null;
            case SCOPE_PROJECT -> projectCode != null;
            case SCOPE_SITE -> siteCode != null;
            default -> throw invalidScope("scope.type", ApiException.badRequest("INVALID_REQUEST", "scopeType"));
        };
        if (!consistent) {
            throw invalidScope("scope", ApiException.badRequest("INVALID_REQUEST", "scopeMismatch"));
        }
        return new ScopeRequest(type, projectCode, siteCode);
    }

    private static ApiException invalidScope(String path, ApiException error) {
        return error.with("path", path);
    }

    private static String name(String raw) {
        String n = raw == null ? "" : raw.strip();
        int length = n.codePointCount(0, n.length());
        if (length < 1 || length > MAX_NAME) {
            throw ApiException.badRequest("INVALID_REQUEST", "dashboardNameLength", MAX_NAME);
        }
        return n;
    }

    /**
     * 解析请求里的范围（第 2 步）：编码在 dashboard.manage 上下文中查询，查到后再按范围判断 dashboard.manage；
     * 不存在与无权不区分，一律 404 {@code SCOPE_NOT_FOUND}。全租户须租户级持有。
     *
     * @param scope 经 {@link #fields} 规范化的范围
     */
    private Target resolveScope(ScopeRequest scope) {
        String projectCode = scope.projectCode();
        String siteCode = scope.siteCode();
        if (projectCode != null) {
            Project p = ScopeAccess.withPermission(DashboardAccess.MANAGE, () -> projects.selectOne(
                    new LambdaQueryWrapper<Project>().eq(Project::getCode, projectCode)));
            if (p == null || !ScopeAccess.allows(DashboardAccess.MANAGE, p.getId(), null)) {
                throw scopeNotFound();
            }
            return new Target(p.getId(), null);
        }
        if (siteCode != null) {
            Site s = ScopeAccess.withPermission(DashboardAccess.MANAGE, () -> sites.selectOne(
                    new LambdaQueryWrapper<Site>().eq(Site::getCode, siteCode)));
            if (s == null || !ScopeAccess.allows(DashboardAccess.MANAGE, s.getProjectId(), s.getId())) {
                throw scopeNotFound();
            }
            return new Target(null, s.getId());
        }
        if (!ScopeAccess.allows(DashboardAccess.MANAGE, null, null)) {
            throw scopeNotFound();
        }
        return Target.TENANT;
    }

    private Dashboard requireVisible(long id, String permission) {
        Dashboard d = dashboards.selectById(id);
        if (d == null || !access.allows(d, permission)) {
            throw notFound(id);
        }
        return d;
    }

    /** 写操作后返回视图：不再按 dashboard.read 过滤（只有 dashboard.manage 的身份也得到生效后的视图）。 */
    private DashboardView get(long id, boolean withLayout) {
        Dashboard d = dashboards.selectById(id);
        if (d == null) {
            throw notFound(id);
        }
        return view(d, scopes(List.of(d)), withLayout);
    }

    /** 一页仪表盘引用的项目与站点（各一次查询）。不按调用者范围过滤：只取编码与名称，且行已对调用者可见。 */
    private record Scopes(Map<Long, Project> projects, Map<Long, Site> sites) {
    }

    private Scopes scopes(List<Dashboard> rows) {
        List<Long> projectIds = rows.stream().map(Dashboard::getScopeProjectId).filter(Objects::nonNull).distinct().toList();
        List<Long> siteIds = rows.stream().map(Dashboard::getScopeSiteId).filter(Objects::nonNull).distinct().toList();
        Map<Long, Project> p = projectIds.isEmpty() ? Map.of() : AuthorizationContext.unscoped(
                () -> projects.selectBatchIds(projectIds)).stream().collect(Collectors.toMap(Project::getId, Function.identity()));
        Map<Long, Site> s = siteIds.isEmpty() ? Map.of() : AuthorizationContext.unscoped(
                () -> sites.selectBatchIds(siteIds)).stream().collect(Collectors.toMap(Site::getId, Function.identity()));
        return new Scopes(p, s);
    }

    private DashboardView view(Dashboard d, Scopes scopes, boolean withLayout) {
        ScopeView scope;
        Long checkProject;
        if (d.getScopeSiteId() != null) {
            Site s = scopes.sites().get(d.getScopeSiteId());
            scope = new ScopeView("SITE", s == null ? null : s.getCode(), s == null ? null : s.getName());
            checkProject = s == null ? null : s.getProjectId();
        } else if (d.getScopeProjectId() != null) {
            Project p = scopes.projects().get(d.getScopeProjectId());
            scope = new ScopeView("PROJECT", p == null ? null : p.getCode(), p == null ? null : p.getName());
            checkProject = d.getScopeProjectId();
        } else {
            scope = new ScopeView("TENANT", null, null);
            checkProject = null;
        }
        return new DashboardView(d.getId(), d.getName(), d.getDescription(), scope,
                d.getWidgetCount() != null ? d.getWidgetCount() : LayoutValidator.widgetCount(d.getLayout()), d.getVersion() == null ? 0 : d.getVersion(),
                d.getCreatedByName(), d.getUpdatedByName(), d.getCreatedAt(), d.getUpdatedAt(),
                access.permissions(checkProject, d.getScopeSiteId()), withLayout ? d.getLayout() : null);
    }

    /** 日志用的范围描述：TENANT、PROJECT:项目 id 或 SITE:站点 id（只含 id，不含名称）。 */
    private static String describe(Long projectId, Long siteId) {
        if (siteId != null) {
            return "SITE:" + siteId;
        }
        return projectId != null ? "PROJECT:" + projectId : "TENANT";
    }

    private static String describe(Dashboard d) {
        return describe(d.getScopeProjectId(), d.getScopeSiteId());
    }

    /** 不存在与无权不区分：同一个 404。 */
    private static ApiException notFound(long id) {
        return ApiException.notFound("DASHBOARD_NOT_FOUND", "named", id);
    }

    private static ApiException versionConflict(Dashboard current) {
        return ApiException.conflict("DASHBOARD_VERSION_CONFLICT", null, current.getUpdatedByName())
                .with("version", current.getVersion())
                .with("updatedByName", current.getUpdatedByName());
    }

    private static ApiException nameExists() {
        return ApiException.conflict("DASHBOARD_NAME_EXISTS");
    }

    private static ApiException scopeNotFound() {
        return ApiException.notFound("SCOPE_NOT_FOUND", "manage");
    }

    /** 并发撞上租户内名称唯一约束时翻译为 409 重名，其他唯一约束原样抛出。 */
    private static RuntimeException translateDuplicate(DuplicateKeyException e) {
        return String.valueOf(e.getMessage()).contains("uk_dashboard_tenant_name") ? nameExists() : e;
    }
}
