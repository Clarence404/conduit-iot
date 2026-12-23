package dev.conduit.server.organization;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceMapper.SiteAssetCount;
import dev.conduit.server.organization.OrganizationTreeDtos.OrganizationTreeView;
import dev.conduit.server.organization.OrganizationTreeDtos.TreeNode;
import dev.conduit.server.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 组织树 {@code GET /api/v1/organization/tree}（V0.6-A spec 2.4 表格第一行、3.1）：调用者可见的项目 → 站点 → 资产整棵树，
 * 每个节点带含后代的设备数与直接设备数。
 * <p>项目、站点、资产分别在 {@code project.read} / {@code site.read} / {@code asset.read} 的授权上下文中查询，由 SQL 范围拦截器过滤；
 * 设备计数在 {@code device.read} 上下文中一次 {@code group by (site_id, asset_id)}，在 Java 中沿树累加，不查 Redis。
 * 只因站点可见才出现的项目（拦截器对 project 表会放行「含有授权站点的项目」，或该项目本身不在 project.read 结果中）
 * 记为占位节点：只有编码与名称，{@code accessible = false}，状态、是否默认与两个计数都为 null。站点不可见的资产不出现。shadow 模式不设上下文，只按租户过滤。
 */
@Service
public class OrganizationTreeService {

    /** 可见节点数超过上限。 */
    public static final String TREE_TOO_LARGE = "TREE_TOO_LARGE";

    private static final Comparator<Project> PROJECT_ORDER =
            Comparator.comparing(Project::getName).thenComparing(Project::getCode);

    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final AssetMapper assets;
    private final DeviceMapper devices;
    /** 可见节点（项目 + 站点 + 资产）上限；只供测试调小的内部属性。 */
    private final int maxNodes;

    public OrganizationTreeService(ProjectMapper projects, SiteMapper sites, AssetMapper assets, DeviceMapper devices,
                                   @Value("${conduit.organization.tree-max-nodes:2000}") int maxNodes) {
        if (maxNodes <= 0) {
            throw new IllegalArgumentException("conduit.organization.tree-max-nodes 必须为正数");
        }
        this.projects = projects;
        this.sites = sites;
        this.assets = assets;
        this.devices = devices;
        this.maxNodes = maxNodes;
    }

    /**
     * 调用者可见的整棵组织树。先确定可见节点并计数，超过上限直接拒绝，之后才查设备计数、建树。
     *
     * @throws ApiException 400 {@code TREE_TOO_LARGE}：可见节点数超过 {@code conduit.organization.tree-max-nodes}
     */
    public OrganizationTreeView tree() {
        List<Project> visibleProjects = ScopeAccess.withPermission("project.read",
                () -> projects.selectList(new LambdaQueryWrapper<Project>().orderByAsc(Project::getName)));
        List<Site> visibleSites = ScopeAccess.withPermission("site.read",
                () -> sites.selectList(new LambdaQueryWrapper<Site>().orderByAsc(Site::getName)));
        List<Asset> visibleAssets = ScopeAccess.withPermission("asset.read",
                () -> assets.selectList(new LambdaQueryWrapper<Asset>().orderByAsc(Asset::getName)));

        // 可访问的项目：project 表谓词会放行含授权站点的项目，须再按项目级 / 租户级持有判断
        Map<Long, Project> accessible = new LinkedHashMap<>();
        Map<Long, Project> placeholders = new HashMap<>();
        for (Project p : visibleProjects) {
            if (ScopeAccess.allows("project.read", p.getId(), null)) {
                accessible.put(p.getId(), p);
            } else {
                placeholders.put(p.getId(), p);
            }
        }
        // 可见站点所属、却不在 project.read 结果中的项目：按 site.read 取编码与名称作占位
        Set<Long> missing = visibleSites.stream().map(Site::getProjectId)
                .filter(id -> !accessible.containsKey(id) && !placeholders.containsKey(id))
                .collect(Collectors.toSet());
        if (!missing.isEmpty()) {
            ScopeAccess.withPermission("site.read", () -> projects.selectBatchIds(missing))
                    .forEach(p -> placeholders.put(p.getId(), p));
        }
        // 站点挂到可访问项目或占位项目下；占位项目只在有可见站点时出现
        List<Site> treeSites = visibleSites.stream()
                .filter(s -> accessible.containsKey(s.getProjectId()) || placeholders.containsKey(s.getProjectId()))
                .toList();
        Set<Long> placeholderInUse = treeSites.stream().map(Site::getProjectId)
                .filter(id -> !accessible.containsKey(id)).collect(Collectors.toSet());
        Set<Long> treeSiteIds = treeSites.stream().map(Site::getId).collect(Collectors.toSet());
        List<Asset> treeAssets = visibleAssets.stream().filter(a -> treeSiteIds.contains(a.getSiteId())).toList();

        int nodeCount = accessible.size() + placeholderInUse.size() + treeSites.size() + treeAssets.size();
        if (nodeCount > maxNodes) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST,
                    "可见的组织节点超过 " + maxNodes + " 个，请改用搜索", TREE_TOO_LARGE);
        }

        Counts counts = Counts.of(ScopeAccess.withPermission("device.read", devices::countBySiteAndAsset));
        Map<Long, List<Site>> sitesByProject = new HashMap<>();
        treeSites.forEach(s -> sitesByProject.computeIfAbsent(s.getProjectId(), k -> new ArrayList<>()).add(s));
        Map<Long, List<Asset>> assetsBySite = new HashMap<>();
        treeAssets.forEach(a -> assetsBySite.computeIfAbsent(a.getSiteId(), k -> new ArrayList<>()).add(a));

        List<Project> roots = new ArrayList<>(accessible.values());
        placeholderInUse.forEach(id -> roots.add(placeholders.get(id)));
        roots.sort(PROJECT_ORDER);
        List<TreeNode> nodes = new ArrayList<>();
        for (Project p : roots) {
            List<TreeNode> siteNodes = sitesByProject.getOrDefault(p.getId(), List.of()).stream()
                    .map(s -> siteNode(s, assetsBySite.getOrDefault(s.getId(), List.of()), counts)).toList();
            boolean isAccessible = accessible.containsKey(p.getId());
            if (isAccessible) {
                int total = siteNodes.stream().mapToInt(TreeNode::deviceCount).sum();
                nodes.add(new TreeNode("PROJECT", p.getCode(), p.getName(), true, null, p.getStatus(),
                        p.getIsDefault(), total, 0, siteNodes));
            } else {
                // 占位项目只给编码与名称（spec 3.1）：不暴露状态、是否默认与计数
                nodes.add(new TreeNode("PROJECT", p.getCode(), p.getName(), false, null, null,
                        null, null, null, siteNodes));
            }
        }
        return new OrganizationTreeView(nodes, nodeCount);
    }

    /** 站点节点：设备数为该站点全部可读设备（含挂在资产上的），直接设备数为不挂资产的设备。 */
    private static TreeNode siteNode(Site site, List<Asset> inSite, Counts counts) {
        Map<Long, List<Asset>> children = new HashMap<>();
        Set<Long> ids = inSite.stream().map(Asset::getId).collect(Collectors.toSet());
        List<Asset> roots = new ArrayList<>();
        for (Asset a : inSite) {
            if (a.getParentId() != null && ids.contains(a.getParentId())) {
                children.computeIfAbsent(a.getParentId(), k -> new ArrayList<>()).add(a);
            } else {
                roots.add(a);
            }
        }
        Set<Long> seen = new HashSet<>();
        List<TreeNode> assetNodes = new ArrayList<>();
        for (Asset root : roots) {
            assetNodes.add(assetNode(root, children, counts, seen));
        }
        return new TreeNode("SITE", site.getCode(), site.getName(), true, null, site.getStatus(), site.getIsDefault(),
                counts.siteTotal(site.getId()), counts.siteDirect(site.getId()), assetNodes);
    }

    /** 资产节点（递归）：设备数 = 直接挂在本资产的设备 + 全部子资产的设备数；seen 防御数据中的环。 */
    private static TreeNode assetNode(Asset asset, Map<Long, List<Asset>> children, Counts counts, Set<Long> seen) {
        seen.add(asset.getId());
        List<TreeNode> childNodes = new ArrayList<>();
        int total = counts.assetDirect(asset.getId());
        for (Asset child : children.getOrDefault(asset.getId(), List.of())) {
            if (seen.contains(child.getId())) {
                continue;
            }
            TreeNode node = assetNode(child, children, counts, seen);
            total += node.deviceCount();
            childNodes.add(node);
        }
        return new TreeNode("ASSET", asset.getCode(), asset.getName(), true, asset.getType(), asset.getStatus(), null,
                total, counts.assetDirect(asset.getId()), childNodes);
    }

    /** 分组计数的索引：站点总数、站点直接设备数、资产直接设备数。 */
    private record Counts(Map<Long, Integer> siteTotal, Map<Long, Integer> siteDirect, Map<Long, Integer> assetDirect) {

        static Counts of(List<SiteAssetCount> rows) {
            Map<Long, Integer> siteTotal = new HashMap<>();
            Map<Long, Integer> siteDirect = new HashMap<>();
            Map<Long, Integer> assetDirect = new HashMap<>();
            for (SiteAssetCount r : rows) {
                siteTotal.merge(r.siteId(), r.count(), Integer::sum);
                if (r.assetId() == null) {
                    siteDirect.merge(r.siteId(), r.count(), Integer::sum);
                } else {
                    assetDirect.merge(r.assetId(), r.count(), Integer::sum);
                }
            }
            return new Counts(siteTotal, siteDirect, assetDirect);
        }

        int siteTotal(long siteId) {
            return siteTotal.getOrDefault(siteId, 0);
        }

        int siteDirect(long siteId) {
            return siteDirect.getOrDefault(siteId, 0);
        }

        int assetDirect(long assetId) {
            return assetDirect.getOrDefault(assetId, 0);
        }
    }
}
