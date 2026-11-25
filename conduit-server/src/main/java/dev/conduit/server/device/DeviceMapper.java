package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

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
     * 在事务中锁定设备行，串行化同一设备的指令下发（保证未结束指令数上限）。
     * id 须来自已经过租户与范围过滤的查询；租户拦截器仍会追加 tenant_id 条件。
     *
     * @return 设备 id；行不存在（或已被删除）时为 null
     */
    @Select("select id from device where id = #{id} for update")
    Long lockById(@Param("id") long id);
}
