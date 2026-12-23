package dev.conduit.server.organization;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 把请求里的范围参数 {@code projectCode} | {@code siteCode} | {@code assetCode}（+ {@code includeDescendants}）解析为
 * {@link OrganizationScope}（V0.6-A spec 2.4、3.2）。
 * <p>组织对象在当前请求的授权上下文中查询（权限码就是请求自身的，如设备列表为 {@code device.read}），由 SQL 范围拦截器
 * 限定为调用者可见的对象；查不到（不存在、其他租户、不可见）一律 400 {@code ORGANIZATION_NOT_FOUND}，不区分，避免探测。
 * shadow 授权模式只按租户过滤。
 */
@Component
public class OrganizationScopeResolver {

    /** 同时给了多个范围参数。 */
    public static final String INVALID_FILTER = "INVALID_FILTER";
    /** 范围参数指向的组织对象不存在或不可见。 */
    public static final String ORGANIZATION_NOT_FOUND = "ORGANIZATION_NOT_FOUND";

    private final ProjectMapper projects;
    private final SiteMapper sites;
    private final AssetMapper assets;

    public OrganizationScopeResolver(ProjectMapper projects, SiteMapper sites, AssetMapper assets) {
        this.projects = projects;
        this.sites = sites;
        this.assets = assets;
    }

    /**
     * 解析范围参数。空白字符串视同未给。
     *
     * @param includeDescendants 只对 assetCode 有意义：null 或 true 含全部后代资产，false 只含直接挂在该资产上的设备
     * @return 三者都没给时为 null（不按组织筛选）
     * @throws ApiException 400 {@code INVALID_FILTER}（给了多个）、400 {@code ORGANIZATION_NOT_FOUND}（查不到）
     */
    public OrganizationScope resolve(String projectCode, String siteCode, String assetCode, Boolean includeDescendants) {
        String project = blankToNull(projectCode);
        String site = blankToNull(siteCode);
        String asset = blankToNull(assetCode);
        int given = (project != null ? 1 : 0) + (site != null ? 1 : 0) + (asset != null ? 1 : 0);
        if (given > 1) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "项目、站点、资产筛选至多选一个", INVALID_FILTER);
        }
        if (project != null) {
            return projectScope(project);
        }
        if (site != null) {
            return siteScope(site);
        }
        if (asset != null) {
            return assetScope(asset, includeDescendants == null || includeDescendants);
        }
        return null;
    }

    private OrganizationScope projectScope(String code) {
        Project p = projects.selectOne(new LambdaQueryWrapper<Project>().eq(Project::getCode, code));
        if (p == null) {
            throw notFound("项目");
        }
        // 项目下调用者可见的站点；设备本身另由拦截器按权限过滤
        List<Long> siteIds = sites.selectList(new LambdaQueryWrapper<Site>().select(Site::getId)
                .eq(Site::getProjectId, p.getId())).stream().map(Site::getId).toList();
        return new OrganizationScope(OrganizationScope.Kind.PROJECT, p.getId(), null, null, siteIds, null);
    }

    private OrganizationScope siteScope(String code) {
        Site s = sites.selectOne(new LambdaQueryWrapper<Site>().eq(Site::getCode, code));
        if (s == null) {
            throw notFound("站点");
        }
        return new OrganizationScope(OrganizationScope.Kind.SITE, s.getProjectId(), s.getId(), null,
                List.of(s.getId()), null);
    }

    private OrganizationScope assetScope(String code, boolean includeDescendants) {
        Asset a = assets.selectOne(new LambdaQueryWrapper<Asset>().eq(Asset::getCode, code));
        Site s = a == null ? null : sites.selectById(a.getSiteId());
        if (s == null) {
            throw notFound("资产");
        }
        List<Long> assetIds;
        if (includeDescendants) {
            // 取该资产所在站点的全部资产（只要 id 与 parent_id），在 Java 中展开后代
            List<Asset> inSite = assets.selectList(new LambdaQueryWrapper<Asset>()
                    .select(Asset::getId, Asset::getParentId).eq(Asset::getSiteId, s.getId()));
            assetIds = AssetTree.subtree(a.getId(), inSite);
        } else {
            assetIds = List.of(a.getId());
        }
        return new OrganizationScope(OrganizationScope.Kind.ASSET, s.getProjectId(), s.getId(), a.getId(),
                List.of(s.getId()), assetIds);
    }

    private static ApiException notFound(String what) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, what + "不存在或无权限", ORGANIZATION_NOT_FOUND);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
