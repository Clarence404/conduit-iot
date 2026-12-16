package dev.conduit.server.organization;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.device.Device;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 设备列表、设备统计、告警列表共用的组织范围筛选（V0.6-A spec 3.2、4.2、4.3）：已解析为数据库 id 的项目 / 站点 / 资产。
 * 由 {@link OrganizationScopeResolver} 按调用者可见的组织对象构造；这里只转换为设备的 {@code site_id} / {@code asset_id} 条件，
 * 设备本身的授权范围仍由 SQL 范围拦截器施加。
 *
 * @param kind      筛选种类
 * @param projectId 所属项目（站点、资产取其站点所属项目）
 * @param siteId    站点（资产取其所在站点）；项目筛选为 null
 * @param assetId   资产；项目与站点筛选为 null
 * @param siteIds   设备须在这些站点中：项目为项目下（调用者可见的）全部站点，站点与资产为单个站点
 * @param assetIds  非 null 时设备还须挂在这些资产上：资产筛选为该资产（含后代时为整棵子树）；项目与站点筛选为 null
 */
public record OrganizationScope(Kind kind, long projectId, Long siteId, Long assetId, List<Long> siteIds,
                                List<Long> assetIds) {

    /** 筛选种类。 */
    public enum Kind { PROJECT, SITE, ASSET }

    public OrganizationScope {
        siteIds = List.copyOf(siteIds);
        assetIds = assetIds == null ? null : List.copyOf(assetIds);
    }

    /**
     * 把范围追加到设备查询：{@code site_id in siteIds}，{@code assetIds} 非 null 时再加 {@code asset_id in assetIds}；
     * 空列表按 {@code -1} 处理，即不命中任何设备（如项目下没有可见站点）。
     */
    public void applyTo(LambdaQueryWrapper<Device> q) {
        q.in(Device::getSiteId, orNone(siteIds));
        if (assetIds != null) {
            q.in(Device::getAssetId, orNone(assetIds));
        }
    }

    /**
     * 范围内设备 id 的子查询文本，供没有设备实体条件的查询（如告警表）以 {@code device_id in (…)} 引用。
     * 只拼接数据库读到的数字 id 与可信的租户 id，不含任何请求字符串。
     *
     * @param tenantId 当前租户 id（子查询显式带租户，与授权谓词的写法一致）
     */
    public String deviceIdSubquery(long tenantId) {
        StringBuilder sql = new StringBuilder("select osd.id from device osd where osd.tenant_id = ").append(tenantId)
                .append(" and osd.site_id in (").append(ids(siteIds)).append(')');
        if (assetIds != null) {
            sql.append(" and osd.asset_id in (").append(ids(assetIds)).append(')');
        }
        return sql.toString();
    }

    private static List<Long> orNone(List<Long> ids) {
        return ids.isEmpty() ? List.of(-1L) : ids;
    }

    private static String ids(List<Long> ids) {
        return orNone(ids).stream().map(String::valueOf).collect(Collectors.joining(","));
    }
}
