package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 设备的 MyBatis-Plus Mapper，所有查询均受租户拦截器过滤。
 */
@Mapper
public interface DeviceMapper extends BaseMapper<Device> {

    /**
     * 按产品与状态分组的设备数（一行）。
     *
     * @param productId 产品 id
     * @param status    ENABLED 或 DISABLED
     * @param count     设备数
     */
    record ProductStatusCount(long productId, String status, int count) {
    }

    /**
     * 当前租户的设备按产品、状态分组计数（一次 GROUP BY 查询）。
     *
     * @param productIds 限定的产品 id；null 表示当前租户全部产品，空集合直接返回空列表（不查库）
     */
    default List<ProductStatusCount> countByProductAndStatus(Collection<Long> productIds) {
        if (productIds != null && productIds.isEmpty()) {
            return List.of();
        }
        QueryWrapper<Device> query = new QueryWrapper<Device>().select("product_id as pid", "status", "count(*) as cnt");
        if (productIds != null) {
            query.in("product_id", productIds);
        }
        query.groupBy("product_id", "status");
        return selectMaps(query).stream()
                .map(r -> new ProductStatusCount(((Number) r.get("pid")).longValue(), (String) r.get("status"),
                        ((Number) r.get("cnt")).intValue()))
                .toList();
    }

    /**
     * 当前租户设备的精简列表，只取 id、product_id、device_key、name、status，供统计在线数与最近上报使用。
     *
     * @param productIds 限定的产品 id；null 表示当前租户全部产品，空集合直接返回空列表（不查库）
     */
    default List<Device> selectBrief(Collection<Long> productIds) {
        if (productIds != null && productIds.isEmpty()) {
            return List.of();
        }
        LambdaQueryWrapper<Device> query = new LambdaQueryWrapper<Device>()
                .select(Device::getId, Device::getProductId, Device::getDeviceKey, Device::getName, Device::getStatus);
        if (productIds != null) {
            query.in(Device::getProductId, productIds);
        }
        return selectList(query);
    }

    /**
     * 按站点、资产分组的设备数（一行，V0.6-A 组织树计数）。
     *
     * @param siteId  站点 id
     * @param assetId 资产 id；不挂资产的设备为 null
     * @param count   设备数（含停用与退役）
     */
    record SiteAssetCount(long siteId, Long assetId, int count) {
    }

    /**
     * 当前租户设备按 (site_id, asset_id) 分组计数（一次 GROUP BY）。经租户与范围拦截器：enforce 下只数当前授权上下文
     * 权限码可见的设备（组织树在 {@code device.read} 上下文中调用）；不按状态过滤。
     */
    default List<SiteAssetCount> countBySiteAndAsset() {
        QueryWrapper<Device> query = new QueryWrapper<Device>()
                .select("site_id as sid", "asset_id as aid", "count(*) as cnt")
                .groupBy("site_id", "asset_id");
        return selectMaps(query).stream()
                .map(r -> new SiteAssetCount(((Number) r.get("sid")).longValue(),
                        r.get("aid") == null ? null : ((Number) r.get("aid")).longValue(),
                        ((Number) r.get("cnt")).intValue()))
                .toList();
    }

    /**
     * 设备导出的明细（V0.6-B spec 4.2）：一次带 join 的查询取产品名与 Key、项目 / 站点 / 资产名、网关 Key、固件版本与创建时间。
     * 经租户与范围拦截器：主表按当前授权上下文过滤，left join 的关联表条件追加在 ON 上，看不到的关联对象为 null、不丢行
     * （与设备视图一致：网关不在范围内时不给网关 Key）。不保证顺序，调用方按 id 重排。调用方须保证集合非空。
     */
    @Select("<script>select d.id, d.device_key, d.name, d.status, d.firmware_version, d.created_at, d.gateway_device_id, "
            + "p.name as product_name, p.product_key, pr.name as project_name, s.name as site_name, "
            + "a.name as asset_name, g.device_key as gateway_key "
            + "from device d "
            + "left join product p on p.id = d.product_id "
            + "left join site s on s.id = d.site_id "
            + "left join project pr on pr.id = s.project_id "
            + "left join asset a on a.id = d.asset_id "
            + "left join device g on g.id = d.gateway_device_id "
            + "where d.id in "
            + "<foreach collection=\"ids\" item=\"i\" open=\"(\" separator=\",\" close=\")\">#{i}</foreach>"
            + "</script>")
    List<DeviceExportRow> selectExportRows(@Param("ids") Collection<Long> ids);

    /**
     * 在事务中按 id 升序锁定一组设备行（V0.6-A 批量调整归属）。固定升序只保证批量归属请求之间不会互相死锁；
     * 其他按不同顺序锁设备行的操作（如网关绑定 / 解绑先锁网关、再锁子设备）仍可能与之形成死锁，由 PostgreSQL 选一方回滚。
     * id 须来自已经过租户与范围过滤的查询；拦截器仍会追加租户与范围条件。调用方须保证集合非空。
     *
     * @return 实际锁到的设备 id（升序）；已被删除的不在其中
     */
    @Select("<script>select id from device where id in "
            + "<foreach collection=\"ids\" item=\"i\" open=\"(\" separator=\",\" close=\")\">#{i}</foreach> "
            + "order by id for update</script>")
    List<Long> lockByIds(@Param("ids") List<Long> ids);

    /**
     * 在事务中锁定设备行，串行化同一设备的指令下发（保证未结束指令数上限）。
     * id 须来自已经过租户与范围过滤的查询；租户拦截器仍会追加 tenant_id 条件。
     *
     * @return 设备 id；行不存在（或已被删除）时为 null
     */
    @Select("select id from device where id = #{id} for update")
    Long lockById(@Param("id") long id);

    /**
     * 某台网关当前的子设备数（V0.4-D，每台网关上限 200 的判断依据）。受租户拦截器限定；上限是网关自身的属性，
     * 调用方须在 {@code AuthorizationContext.unscoped} 内调用，使计数不受调用者授权范围限定（否则可经多个受限账号绕过上限）。
     * 调用方须已锁定网关设备行，计数才与并发绑定串行。
     */
    @Select("select count(*) from device where gateway_device_id = #{gatewayId}")
    int countChildren(@Param("gatewayId") long gatewayId);

    /**
     * 某台网关的全部子设备（只取 id 与 deviceKey）。调用方须在 {@code AuthorizationContext.unscoped} 内调用（同 {@link #countChildren}）：
     * 删除网关时须为每台子设备清缓存、发布解绑事件，与调用者能否看到该子设备无关。
     */
    @Select("select id, device_key from device where gateway_device_id = #{gatewayId}")
    List<Device> selectChildKeys(@Param("gatewayId") long gatewayId);

    /**
     * 批量版 {@link #countChildren}：一组网关各自的子设备数，没有子设备的网关不出现（键 gid 为网关设备 id，值 cnt 为台数）。
     * 调用方须保证集合非空，并在 {@code AuthorizationContext.unscoped} 内调用。批量导入预览用，不加锁，只作校验提示；提交时会在锁内重新计数。
     */
    @Select("<script>select gateway_device_id as gid, count(*) as cnt from device where gateway_device_id in "
            + "<foreach collection=\"ids\" item=\"i\" open=\"(\" separator=\",\" close=\")\">#{i}</foreach> "
            + "group by gateway_device_id</script>")
    List<Map<String, Object>> countChildrenByGateway(@Param("ids") Collection<Long> ids);
}
