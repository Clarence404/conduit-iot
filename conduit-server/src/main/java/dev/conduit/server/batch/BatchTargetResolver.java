package dev.conduit.server.batch;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.batch.BatchJobDtos.TargetRequest;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.organization.Asset;
import dev.conduit.server.organization.AssetMapper;
import dev.conduit.server.organization.AssetTree;
import dev.conduit.server.organization.Project;
import dev.conduit.server.organization.ProjectMapper;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.web.ApiException;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 批量任务的圈选（V0.4-A3 spec 6.2、6.4、6.5）：产品 + 至多一个项目 / 站点 / 资产（含全部子资产），或全租户，
 * 或「来源任务中失败 / 未知的设备」。只取启用的设备。
 * <p>两步（权限点随任务类型：{@link BatchJobType#targetPermission()}）：
 * <ol>
 *   <li>{@link #resolve} 在当前请求的授权上下文（batch.manage）下解析圈选对象，并要求调用者在该范围上持有
 *       batch.manage（全租户须租户级持有），对象不存在或不在范围内一律 404；得到任务范围与展示快照。</li>
 *   <li>{@link #count} / {@link #sample} / {@link #devices} 以任务类型的目标权限点（{@code device.command} 或
 *       {@code device.secret.rotate}）替换授权上下文后查设备，SQL 范围拦截器只留下调用者持有该权限的设备（范围外的不出现、不计数）。</li>
 * </ol>
 * shadow 授权模式（无授权上下文）只按租户过滤，与单设备接口一致。设备按 device_key 排序。
 */
@Component
public class BatchTargetResolver {

    /** 圈选种类。 */
    public enum Kind { TENANT, PROJECT, SITE, ASSET, JOB }

    private static final Set<BatchItemState> RETRY_STATES = Set.of(BatchItemState.FAILED, BatchItemState.UNKNOWN);

    private final DeviceMapper devices;
    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final AssetMapper assets;
    private final BatchJobMapper jobs;
    private final ObjectMapper json;

    public BatchTargetResolver(DeviceMapper devices, ProjectMapper projects, SiteMapper sites, AssetMapper assets,
                               BatchJobMapper jobs, ObjectMapper json) {
        this.devices = devices;
        this.projects = projects;
        this.sites = sites;
        this.assets = assets;
        this.jobs = jobs;
        this.json = json;
    }

    /**
     * 解析后的圈选：任务范围、展示快照与查设备所需的条件。
     *
     * @param scopeProjectId 任务范围项目（资产 / 站点取其所属项目）；全租户为 null
     * @param scopeSiteId    任务范围站点（资产取其所属站点）；项目或全租户为 null
     * @param snapshot       写入 batch_job.target 的展示快照
     * @param siteIds        PROJECT：项目下全部站点；其他种类为空
     * @param assetIds       ASSET：该资产及其全部子资产；其他种类为空
     * @param fromJobId      JOB：来源任务 id
     * @param states         JOB：取来源任务中这些状态的设备
     */
    public record TargetScope(Kind kind, Long scopeProjectId, Long scopeSiteId, ObjectNode snapshot,
                              List<Long> siteIds, List<Long> assetIds, Long fromJobId, Set<BatchItemState> states) {
    }

    /**
     * 解析圈选对象并检查 batch.manage 覆盖圈选范围。
     *
     * @throws ApiException 400 圈选条件格式错误（多选、id 与编码同填、来源任务状态非法、来源任务产品不一致）；
     *                      404 对象不存在或不在调用者 batch.manage 范围内（全租户须租户级持有）
     */
    public TargetScope resolve(Product product, TargetRequest target) {
        TargetRequest t = target == null ? new TargetRequest(null, null, null, null, null, null, null, null) : target;
        boolean project = t.projectId() != null || t.projectCode() != null;
        boolean site = t.siteId() != null || t.siteCode() != null;
        boolean asset = t.assetId() != null || t.assetCode() != null;
        boolean job = t.fromJobId() != null;
        int chosen = (project ? 1 : 0) + (site ? 1 : 0) + (asset ? 1 : 0) + (job ? 1 : 0);
        if (chosen > 1) {
            throw ApiException.badRequest("INVALID_REQUEST", "targetMultiple");
        }
        if ((t.projectId() != null && t.projectCode() != null) || (t.siteId() != null && t.siteCode() != null)
                || (t.assetId() != null && t.assetCode() != null)) {
            throw ApiException.badRequest("INVALID_REQUEST", "targetIdAndCode");
        }
        if (!job && t.states() != null) {
            throw ApiException.badRequest("INVALID_REQUEST", "statesWithoutJob");
        }
        if (project) {
            return projectScope(t);
        }
        if (site) {
            return siteScope(t);
        }
        if (asset) {
            return assetScope(t);
        }
        if (job) {
            return jobScope(product, t);
        }
        if (!BatchAccess.allows(BatchAccess.MANAGE, null, null)) {
            throw ApiException.notFound("NOT_FOUND", "batchTenantScope");
        }
        ObjectNode snapshot = json.createObjectNode().put("type", Kind.TENANT.name());
        return new TargetScope(Kind.TENANT, null, null, snapshot, List.of(), List.of(), null, Set.of());
    }

    private TargetScope projectScope(TargetRequest t) {
        Project p = projects.selectOne(new LambdaQueryWrapper<Project>()
                .eq(t.projectId() != null, Project::getId, t.projectId())
                .eq(t.projectCode() != null, Project::getCode, t.projectCode()));
        if (p == null || !BatchAccess.allows(BatchAccess.MANAGE, p.getId(), null)) {
            throw ApiException.notFound("PROJECT_NOT_FOUND");
        }
        List<Long> siteIds = sites.selectList(new LambdaQueryWrapper<Site>().select(Site::getId)
                .eq(Site::getProjectId, p.getId())).stream().map(Site::getId).toList();
        ObjectNode snapshot = json.createObjectNode().put("type", Kind.PROJECT.name());
        putProject(snapshot, p);
        return new TargetScope(Kind.PROJECT, p.getId(), null, snapshot, siteIds, List.of(), null, Set.of());
    }

    private TargetScope siteScope(TargetRequest t) {
        Site s = sites.selectOne(new LambdaQueryWrapper<Site>()
                .eq(t.siteId() != null, Site::getId, t.siteId())
                .eq(t.siteCode() != null, Site::getCode, t.siteCode()));
        if (s == null || !BatchAccess.allows(BatchAccess.MANAGE, s.getProjectId(), s.getId())) {
            throw ApiException.notFound("SITE_NOT_FOUND");
        }
        ObjectNode snapshot = json.createObjectNode().put("type", Kind.SITE.name());
        putProject(snapshot, projects.selectById(s.getProjectId()));
        putSite(snapshot, s);
        return new TargetScope(Kind.SITE, s.getProjectId(), s.getId(), snapshot, List.of(), List.of(), null, Set.of());
    }

    private TargetScope assetScope(TargetRequest t) {
        Asset a = assets.selectOne(new LambdaQueryWrapper<Asset>()
                .eq(t.assetId() != null, Asset::getId, t.assetId())
                .eq(t.assetCode() != null, Asset::getCode, t.assetCode()));
        Site s = a == null ? null : sites.selectById(a.getSiteId());
        if (s == null || !BatchAccess.allows(BatchAccess.MANAGE, s.getProjectId(), s.getId())) {
            throw ApiException.notFound("ASSET_NOT_FOUND");
        }
        List<Asset> inSite = assets.selectList(new LambdaQueryWrapper<Asset>()
                .select(Asset::getId, Asset::getParentId).eq(Asset::getSiteId, s.getId()));
        ObjectNode snapshot = json.createObjectNode().put("type", Kind.ASSET.name());
        putProject(snapshot, projects.selectById(s.getProjectId()));
        putSite(snapshot, s);
        snapshot.put("assetId", a.getId()).put("assetCode", a.getCode()).put("assetName", a.getName());
        return new TargetScope(Kind.ASSET, s.getProjectId(), s.getId(), snapshot, List.of(),
                subtree(a.getId(), inSite), null, Set.of());
    }

    /**
     * 「对失败设备新建任务」：来源任务须对调用者可见（batch.read），其范围须在 batch.manage 内，产品须一致；
     * 新任务沿用来源任务的范围。
     */
    private TargetScope jobScope(Product product, TargetRequest t) {
        Set<BatchItemState> states = retryStates(t.states());
        BatchJob source = jobs.selectById(t.fromJobId());
        if (source == null
                || !BatchAccess.allows(BatchAccess.READ, source.getScopeProjectId(), source.getScopeSiteId())
                || !BatchAccess.allows(BatchAccess.MANAGE, source.getScopeProjectId(), source.getScopeSiteId())) {
            throw ApiException.notFound("BATCH_JOB_NOT_FOUND", "source");
        }
        if (!Objects.equals(source.getProductId(), product.getId())) {
            throw ApiException.badRequest("INVALID_REQUEST", "sourceJobProduct");
        }
        ObjectNode snapshot = json.createObjectNode().put("type", Kind.JOB.name());
        snapshot.put("fromJobId", source.getId()).put("fromJobName", source.getName());
        ArrayNode stateArray = snapshot.putArray("states");
        states.stream().map(Enum::name).sorted().forEach(stateArray::add);
        if (source.getTarget() != null && source.getTarget().isObject()) {
            snapshot.set("source", source.getTarget());
        }
        return new TargetScope(Kind.JOB, source.getScopeProjectId(), source.getScopeSiteId(), snapshot, List.of(),
                List.of(), source.getId(), states);
    }

    /** 来源任务中可重新圈选的状态：只能是 FAILED / UNKNOWN，缺省为两者。 */
    static Set<BatchItemState> retryStates(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return RETRY_STATES;
        }
        Set<BatchItemState> out = new LinkedHashSet<>();
        for (String s : requested) {
            BatchItemState state = Arrays.stream(BatchItemState.values()).filter(v -> v.name().equals(s))
                    .findFirst().orElse(null);
            if (state == null || !RETRY_STATES.contains(state)) {
                throw ApiException.badRequest("INVALID_REQUEST", "sourceJobStates");
            }
            out.add(state);
        }
        return Set.copyOf(out);
    }

    /** 资产及其全部子孙资产的 id，见 {@link AssetTree#subtree}。 */
    static List<Long> subtree(long rootId, List<Asset> inSite) {
        return AssetTree.subtree(rootId, inSite);
    }

    /**
     * 圈选的设备数（启用、在调用者 {@code permission} 范围内；已退役、停用的设备不计）。
     *
     * @param permission 任务类型的目标权限点（{@link BatchJobType#targetPermission()}）
     */
    public int count(Product product, TargetScope scope, String permission) {
        return BatchAccess.withPermission(permission, () -> {
            LambdaQueryWrapper<Device> q = query(product, scope);
            return q == null ? 0 : devices.selectCount(q).intValue();
        });
    }

    /** 按 device_key 排序的前 {@code limit} 台（只取 id、device_key、name）。 */
    public List<Device> sample(Product product, TargetScope scope, int limit, String permission) {
        return BatchAccess.withPermission(permission, () -> {
            LambdaQueryWrapper<Device> q = query(product, scope);
            if (q == null) {
                return List.<Device>of();
            }
            q.select(Device::getId, Device::getDeviceKey, Device::getName).orderByAsc(Device::getDeviceKey);
            return devices.selectPage(new Page<Device>(1, limit, false), q).getRecords();
        });
    }

    /** 全部目标设备（只取 id、device_key、name），按 device_key 排序。调用方须先用 {@link #count} 检查上限。 */
    public List<Device> devices(Product product, TargetScope scope, String permission) {
        return BatchAccess.withPermission(permission, () -> {
            LambdaQueryWrapper<Device> q = query(product, scope);
            if (q == null) {
                return List.<Device>of();
            }
            q.select(Device::getId, Device::getDeviceKey, Device::getName).orderByAsc(Device::getDeviceKey);
            return devices.selectList(q);
        });
    }

    /** 设备查询条件；圈选必然为空（项目下没有站点）时返回 null。 */
    private LambdaQueryWrapper<Device> query(Product product, TargetScope scope) {
        LambdaQueryWrapper<Device> q = new LambdaQueryWrapper<Device>()
                .eq(Device::getProductId, product.getId())
                .eq(Device::getStatus, Device.ENABLED);
        switch (scope.kind()) {
            case TENANT -> {
                // 只按产品、状态与（拦截器追加的）租户 / 授权范围
            }
            case PROJECT -> {
                if (scope.siteIds().isEmpty()) {
                    return null;
                }
                q.in(Device::getSiteId, scope.siteIds());
            }
            case SITE -> q.eq(Device::getSiteId, scope.scopeSiteId());
            case ASSET -> q.in(Device::getAssetId, scope.assetIds());
            case JOB -> {
                // 任务 id 为可信的 long，状态取自枚举名：拼接安全
                String states = scope.states().stream().map(s -> "'" + s.name() + "'").sorted()
                        .collect(Collectors.joining(","));
                q.inSql(Device::getId, "select i.device_id from batch_job_item i where i.job_id = "
                        + scope.fromJobId() + " and i.device_id is not null and i.state in (" + states + ")");
            }
        }
        return q;
    }

    private static void putProject(ObjectNode snapshot, Project p) {
        if (p != null) {
            snapshot.put("projectId", p.getId()).put("projectCode", p.getCode()).put("projectName", p.getName());
        }
    }

    private static void putSite(ObjectNode snapshot, Site s) {
        snapshot.put("siteId", s.getId()).put("siteCode", s.getCode()).put("siteName", s.getName());
    }
}
