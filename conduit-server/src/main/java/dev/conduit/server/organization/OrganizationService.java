package dev.conduit.server.organization;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.dashboard.DashboardMapper;
import dev.conduit.server.report.ReportScheduleMapper;
import dev.conduit.server.forward.DataForwardMapper;
import dev.conduit.server.webhook.WebhookMapper;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.organization.OrganizationDtos.AssetView;
import dev.conduit.server.organization.OrganizationDtos.CustomerView;
import dev.conduit.server.organization.OrganizationDtos.ProjectView;
import dev.conduit.server.organization.OrganizationDtos.SaveAssetRequest;
import dev.conduit.server.organization.OrganizationDtos.SaveCustomerRequest;
import dev.conduit.server.organization.OrganizationDtos.SaveProjectRequest;
import dev.conduit.server.organization.OrganizationDtos.SaveSiteRequest;
import dev.conduit.server.organization.OrganizationDtos.SiteView;
import dev.conduit.server.web.ApiException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.zone.ZoneRulesException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * V0.3-B1 组织骨架的增删改查与层级约束。
 * <p>V0.6-A：被仪表盘引用为范围的项目 / 站点不能删除（409 {@code SCOPE_IN_USE}）；先查引用数，范围外键（不级联）作为并发兜底，
 * 撞上时同样翻译为该错误。V0.6-C：报表计划同样引用项目 / 站点为范围，引用数为「仪表盘数 + 报表计划数」，外键兜底另识别
 * {@code fk_report_schedule_project} / {@code fk_report_schedule_site}。
 */
@Service
public class OrganizationService {
    private static final int MAX_ASSET_DEPTH = 8;

    private final CustomerMapper customers;
    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final AssetMapper assets;
    private final DeviceMapper devices;
    private final DashboardMapper dashboards;
    private final ReportScheduleMapper reports;
    private final WebhookMapper webhooks;
    private final DataForwardMapper forwards;
    private final Clock clock;
    @org.springframework.beans.factory.annotation.Autowired
    private dev.conduit.server.authorization.AuthorizationMapper authorizations;

    public OrganizationService(CustomerMapper customers, ProjectMapper projects, SiteMapper sites,
                               AssetMapper assets, DeviceMapper devices, DashboardMapper dashboards,
                               ReportScheduleMapper reports, WebhookMapper webhooks, DataForwardMapper forwards, Clock clock) {
        this.customers = customers;
        this.projects = projects;
        this.sites = sites;
        this.assets = assets;
        this.devices = devices;
        this.dashboards = dashboards;
        this.reports = reports;
        this.webhooks = webhooks;
        this.forwards = forwards;
        this.clock = clock;
    }

    public List<CustomerView> customers() {
        return customers.selectList(new LambdaQueryWrapper<Customer>().orderByAsc(Customer::getName))
                .stream().map(CustomerView::of).toList();
    }

    public CustomerView createCustomer(SaveCustomerRequest request) {
        ensureCustomerCodeAvailable(request.code(), null);
        Customer value = new Customer();
        value.setCode(request.code());
        value.setName(request.name().trim());
        value.setStatus(request.status());
        customers.insert(value);
        return CustomerView.of(customers.selectById(value.getId()));
    }

    public CustomerView updateCustomer(String code, SaveCustomerRequest request) {
        requireSameCode(code, request.code());
        Customer value = requireCustomer(code);
        value.setName(request.name().trim());
        value.setStatus(request.status());
        value.setUpdatedAt(now());
        customers.updateById(value);
        return CustomerView.of(value);
    }

    public void deleteCustomer(String code) {
        Customer value = requireCustomer(code);
        if (projects.exists(new LambdaQueryWrapper<Project>().eq(Project::getCustomerId, value.getId()))) {
            throw ApiException.conflict("CUSTOMER_IN_USE");
        }
        customers.deleteById(value.getId());
    }

    public List<ProjectView> projects() {
        List<Project> rows = projects.selectList(new LambdaQueryWrapper<Project>().orderByAsc(Project::getName));
        List<Long> customerIds = rows.stream().map(Project::getCustomerId).filter(id -> id != null).distinct().toList();
        Map<Long, String> customerCodes = customerIds.isEmpty()
                ? new HashMap<>() : codes(customers.selectBatchIds(customerIds));
        return rows.stream().map(p -> new ProjectView(p.getCode(), p.getName(), customerCodes.get(p.getCustomerId()),
                p.getStatus(), Boolean.TRUE.equals(p.getIsDefault()), p.getCreatedAt(), permissions(p.getId(),null))).toList();
    }

    public ProjectView createProject(SaveProjectRequest request) {
        ensureProjectCodeAvailable(request.code(), null);
        Customer customer = optionalCustomer(request.customerCode());
        Project value = new Project();
        value.setCustomerId(customer == null ? null : customer.getId());
        value.setCode(request.code());
        value.setName(request.name().trim());
        value.setStatus(request.status());
        value.setIsDefault(false);
        projects.insert(value);
        return projectView(projects.selectById(value.getId()), customer);
    }

    public ProjectView updateProject(String code, SaveProjectRequest request) {
        requireSameCode(code, request.code());
        Project value = requireProject(code);
        Customer customer = optionalCustomer(request.customerCode());
        value.setCustomerId(customer == null ? null : customer.getId());
        value.setName(request.name().trim());
        value.setStatus(request.status());
        value.setUpdatedAt(now());
        projects.updateById(value);
        return projectView(value, customer);
    }

    public void deleteProject(String code) {
        Project value = requireProject(code);
        if(authorizations.projectBindings(value.getId())>0) throw ApiException.conflict("PROJECT_IN_USE", "members");
        if (Boolean.TRUE.equals(value.getIsDefault())) {
            throw ApiException.conflict("DEFAULT_PROJECT_PROTECTED");
        }
        if (sites.exists(new LambdaQueryWrapper<Site>().eq(Site::getProjectId, value.getId()))) {
            throw ApiException.conflict("PROJECT_IN_USE", "sites");
        }
        requireUnreferenced(projectReferences(value.getId()));
        try {
            projects.deleteById(value.getId());
        } catch (DataIntegrityViolationException e) {
            // 查引用与删除之间新建了以此为范围的仪表盘或报表计划：范围外键兜底
            String m = String.valueOf(e.getMessage());
            if (m.contains("fk_dashboard_project") || m.contains("fk_report_schedule_project")) {
                throw scopeInUse(projectReferences(value.getId()));
            }
            throw e;
        }
    }

    public List<SiteView> sites() {
        List<Site> rows = sites.selectList(new LambdaQueryWrapper<Site>().orderByAsc(Site::getName));
        Map<Long, String> projectCodes = projectCodes(rows.stream().map(Site::getProjectId).distinct().toList());
        return rows.stream().map(s -> siteView(s, projectCodes.get(s.getProjectId()))).toList();
    }

    public SiteView createSite(SaveSiteRequest request) {
        ensureSiteCodeAvailable(request.code(), null);
        Project project = requireProject(request.projectCode());
        requireTimezone(request.timezone());
        Site value = new Site();
        value.setProjectId(project.getId());
        value.setCode(request.code());
        value.setName(request.name().trim());
        value.setTimezone(request.timezone());
        value.setStatus(request.status());
        value.setIsDefault(false);
        sites.insert(value);
        return siteView(sites.selectById(value.getId()), project.getCode());
    }

    public SiteView updateSite(String code, SaveSiteRequest request) {
        requireSameCode(code, request.code());
        Site value = requireSite(code);
        Project project = requireProject(request.projectCode());
        if(!project.getId().equals(value.getProjectId()) && authorizations.siteBindings(value.getId())>0)
            throw ApiException.conflict("SITE_IN_USE", "membersMove");
        if (!project.getId().equals(value.getProjectId())
                && (assets.exists(new LambdaQueryWrapper<Asset>().eq(Asset::getSiteId, value.getId()))
                || devices.exists(new LambdaQueryWrapper<Device>().eq(Device::getSiteId, value.getId())))) {
            throw ApiException.conflict("SITE_IN_USE", "childrenMove");
        }
        requireTimezone(request.timezone());
        value.setProjectId(project.getId());
        value.setName(request.name().trim());
        value.setTimezone(request.timezone());
        value.setStatus(request.status());
        value.setUpdatedAt(now());
        sites.updateById(value);
        return siteView(value, project.getCode());
    }

    public void deleteSite(String code) {
        Site value = requireSite(code);
        if(authorizations.siteBindings(value.getId())>0) throw ApiException.conflict("SITE_IN_USE", "members");
        if (Boolean.TRUE.equals(value.getIsDefault())) {
            throw ApiException.conflict("DEFAULT_SITE_PROTECTED");
        }
        if (assets.exists(new LambdaQueryWrapper<Asset>().eq(Asset::getSiteId, value.getId()))
                || devices.exists(new LambdaQueryWrapper<Device>().eq(Device::getSiteId, value.getId()))) {
            throw ApiException.conflict("SITE_IN_USE", "children");
        }
        requireUnreferenced(siteReferences(value.getId()));
        try {
            sites.deleteById(value.getId());
        } catch (DataIntegrityViolationException e) {
            // 查引用与删除之间新建了以此为范围的仪表盘或报表计划：范围外键兜底
            String m = String.valueOf(e.getMessage());
            if (m.contains("fk_dashboard_site") || m.contains("fk_report_schedule_site")) {
                throw scopeInUse(siteReferences(value.getId()));
            }
            throw e;
        }
    }

    /** 以该项目为范围的仪表盘数 + 报表计划数 + 数据推送数（当前租户）。 */
    private long projectReferences(long projectId) {
        return dashboards.countByProject(projectId) + reports.countByProject(projectId) + webhooks.countByProject(projectId)
                + forwards.countByProject(projectId);
    }

    /** 以该站点为范围的仪表盘数 + 报表计划数 + 数据推送数（当前租户）。 */
    private long siteReferences(long siteId) {
        return dashboards.countBySite(siteId) + reports.countBySite(siteId) + webhooks.countBySite(siteId) + forwards.countBySite(siteId);
    }

    /** 引用数大于 0 时 409 {@code SCOPE_IN_USE}。 */
    private static void requireUnreferenced(long references) {
        if (references > 0) {
            throw scopeInUse(references);
        }
    }

    /** 409 {@code SCOPE_IN_USE}：「有 N 个仪表盘、报表计划或数据推送以此为范围，请先修改或删除」（兜底路径上 N 至少记为 1）。 */
    private static ApiException scopeInUse(long references) {
        return ApiException.conflict("SCOPE_IN_USE", null, Math.max(references, 1));
    }

    public List<AssetView> assets() {
        List<Asset> rows = assets.selectList(new LambdaQueryWrapper<Asset>().orderByAsc(Asset::getName));
        Map<Long, String> siteCodes = siteCodes(rows.stream().map(Asset::getSiteId).distinct().toList());
        Map<Long, String> assetCodes = new HashMap<>();
        rows.forEach(a -> assetCodes.put(a.getId(), a.getCode()));
        return rows.stream().map(a -> assetView(a, siteCodes.get(a.getSiteId()), assetCodes.get(a.getParentId()))).toList();
    }

    @Transactional
    public AssetView createAsset(SaveAssetRequest request) {
        ensureAssetCodeAvailable(request.code(), null);
        Site site = requireSite(request.siteCode());
        Asset parent = optionalAsset(request.parentCode());
        requireParentInSite(parent, site);
        requireDepth(parent, null);
        Asset value = new Asset();
        value.setSiteId(site.getId());
        value.setParentId(parent == null ? null : parent.getId());
        value.setCode(request.code());
        value.setName(request.name().trim());
        value.setType(blankToNull(request.type()));
        value.setStatus(request.status());
        assets.insert(value);
        return assetView(assets.selectById(value.getId()), site.getCode(), parent == null ? null : parent.getCode());
    }

    @Transactional
    public AssetView updateAsset(String code, SaveAssetRequest request) {
        requireSameCode(code, request.code());
        Asset value = requireAsset(code);
        Site site = requireSite(request.siteCode());
        if (!site.getId().equals(value.getSiteId())) {
            throw ApiException.conflict("ASSET_SITE_IMMUTABLE");
        }
        Asset parent = optionalAsset(request.parentCode());
        requireParentInSite(parent, site);
        requireDepth(parent, value.getId());
        value.setParentId(parent == null ? null : parent.getId());
        value.setName(request.name().trim());
        value.setType(blankToNull(request.type()));
        value.setStatus(request.status());
        value.setUpdatedAt(now());
        assets.updateById(value);
        return assetView(value, site.getCode(), parent == null ? null : parent.getCode());
    }

    public void deleteAsset(String code) {
        Asset value = requireAsset(code);
        if (assets.exists(new LambdaQueryWrapper<Asset>().eq(Asset::getParentId, value.getId()))) {
            throw ApiException.conflict("ASSET_IN_USE", "children");
        }
        if (devices.exists(new LambdaQueryWrapper<Device>().eq(Device::getAssetId, value.getId()))) {
            throw ApiException.conflict("ASSET_IN_USE", "devices");
        }
        assets.deleteById(value.getId());
    }

    public Site requireSite(String code) {
        Site value = sites.selectOne(new LambdaQueryWrapper<Site>().eq(Site::getCode, code));
        if (value == null) {
            throw ApiException.notFound("SITE_NOT_FOUND", "named", code);
        }
        return value;
    }

    public Asset optionalAsset(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return requireAsset(code);
    }

    /** 当前租户内按 id 取资产；设备归属展示使用。 */
    public Asset optionalAssetById(long id) {
        return assets.selectById(id);
    }

    private Customer requireCustomer(String code) {
        Customer value = customers.selectOne(new LambdaQueryWrapper<Customer>().eq(Customer::getCode, code));
        if (value == null) throw ApiException.notFound("CUSTOMER_NOT_FOUND", "named", code);
        return value;
    }

    private Customer optionalCustomer(String code) {
        return code == null || code.isBlank() ? null : requireCustomer(code);
    }

    private Project requireProject(String code) {
        Project value = projects.selectOne(new LambdaQueryWrapper<Project>().eq(Project::getCode, code));
        if (value == null) throw ApiException.notFound("PROJECT_NOT_FOUND", "named", code);
        return value;
    }

    private Asset requireAsset(String code) {
        Asset value = assets.selectOne(new LambdaQueryWrapper<Asset>().eq(Asset::getCode, code));
        if (value == null) throw ApiException.notFound("ASSET_NOT_FOUND", "named", code);
        return value;
    }

    private void requireParentInSite(Asset parent, Site site) {
        if (parent != null && !parent.getSiteId().equals(site.getId())) {
            throw ApiException.badRequest("ASSET_PARENT_SITE_MISMATCH");
        }
    }

    private void requireDepth(Asset parent, Long movingId) {
        int depth = 1;
        Asset current = parent;
        while (current != null) {
            if (current.getId().equals(movingId)) {
                throw ApiException.conflict("ASSET_HIERARCHY_CYCLE");
            }
            if (++depth > MAX_ASSET_DEPTH) {
                throw ApiException.conflict("ASSET_TOO_DEEP", null, MAX_ASSET_DEPTH);
            }
            current = current.getParentId() == null ? null : assets.selectById(current.getParentId());
        }
    }

    private void ensureCustomerCodeAvailable(String code, Long excludingId) {
        LambdaQueryWrapper<Customer> query = new LambdaQueryWrapper<Customer>().eq(Customer::getCode, code);
        if (excludingId != null) query.ne(Customer::getId, excludingId);
        if (customers.selectOne(query) != null) throw ApiException.conflict("CUSTOMER_CODE_EXISTS", null, code);
    }

    private void ensureProjectCodeAvailable(String code, Long excludingId) {
        LambdaQueryWrapper<Project> query = new LambdaQueryWrapper<Project>().eq(Project::getCode, code);
        if (excludingId != null) query.ne(Project::getId, excludingId);
        if (projects.selectOne(query) != null) throw ApiException.conflict("PROJECT_CODE_EXISTS", null, code);
    }

    private void ensureSiteCodeAvailable(String code, Long excludingId) {
        LambdaQueryWrapper<Site> query = new LambdaQueryWrapper<Site>().eq(Site::getCode, code);
        if (excludingId != null) query.ne(Site::getId, excludingId);
        if (sites.selectOne(query) != null) throw ApiException.conflict("SITE_CODE_EXISTS", null, code);
    }

    private void ensureAssetCodeAvailable(String code, Long excludingId) {
        LambdaQueryWrapper<Asset> query = new LambdaQueryWrapper<Asset>().eq(Asset::getCode, code);
        if (excludingId != null) query.ne(Asset::getId, excludingId);
        if (assets.selectOne(query) != null) throw ApiException.conflict("ASSET_CODE_EXISTS", null, code);
    }

    private static void requireSameCode(String pathCode, String bodyCode) {
        if (!pathCode.equals(bodyCode)) {
            throw ApiException.badRequest("CODE_IMMUTABLE");
        }
    }

    private static void requireTimezone(String timezone) {
        try {
            ZoneId.of(timezone);
        } catch (ZoneRulesException e) {
            throw ApiException.badRequest("INVALID_TIMEZONE", "notFound", timezone);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    private ProjectView projectView(Project p, Customer c) {
        return new ProjectView(p.getCode(), p.getName(), c == null ? null : c.getCode(), p.getStatus(),
                Boolean.TRUE.equals(p.getIsDefault()), p.getCreatedAt(), permissions(p.getId(),null));
    }

    private SiteView siteView(Site s, String projectCode) {
        return new SiteView(s.getCode(), s.getName(), projectCode, s.getTimezone(), s.getStatus(),
                Boolean.TRUE.equals(s.getIsDefault()), s.getCreatedAt(), permissions(s.getProjectId(),s.getId()));
    }

    private AssetView assetView(Asset a, String siteCode, String parentCode) {
        Site site=dev.conduit.server.authorization.AuthorizationContext.current()==null ? null : sites.selectById(a.getSiteId());
        return new AssetView(a.getCode(), a.getName(), siteCode, parentCode, a.getType(), a.getStatus(), a.getCreatedAt(), permissions(site==null ? null : site.getProjectId(),a.getSiteId()));
    }

    private static java.util.Set<String> permissions(Long project,Long site) {
        return dev.conduit.server.authorization.AuthorizationContext.permissions(project,site);
    }

    private Map<Long, String> projectCodes(List<Long> ids) {
        if (ids.isEmpty()) return new HashMap<>();
        Map<Long, String> result = new HashMap<>();
        projects.selectBatchIds(ids).forEach(p -> result.put(p.getId(), p.getCode()));
        return result;
    }

    private Map<Long, String> siteCodes(List<Long> ids) {
        if (ids.isEmpty()) return new HashMap<>();
        Map<Long, String> result = new HashMap<>();
        sites.selectBatchIds(ids).forEach(s -> result.put(s.getId(), s.getCode()));
        return result;
    }

    private static Map<Long, String> codes(List<Customer> rows) {
        Map<Long, String> result = new HashMap<>();
        rows.forEach(c -> result.put(c.getId(), c.getCode()));
        return result;
    }
}
