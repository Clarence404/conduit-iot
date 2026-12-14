package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * 系统模式下按网关 deviceKey 跨租户查子设备（V0.4-D 网关掉线级联专用，须经
 * {@code TenantContext.callAsSystem("gateway-cascade", …)} 调用）。流水线处理 EMQX 断开事件时没有租户上下文，
 * 先经 Redis 网关 Key 集合筛出网关（普通设备不到这里），再按全局唯一的 deviceKey 一次查出本批断开的网关的子设备；
 * 子设备与网关同租户由组合外键保证，连接条件里另带 {@code tenant_id} 以使用部分索引 {@code idx_device_gateway}。
 */
@Mapper
public interface GatewayChildrenMapper {

    /**
     * 一台子设备及其所属网关。
     *
     * @param gatewayKey 网关的 deviceKey
     * @param childKey   子设备的 deviceKey
     * @param productKey 子设备所属产品的 productKey
     */
    record GatewayChild(String gatewayKey, String childKey, String productKey) {
    }

    /**
     * 一组网关 deviceKey 的全部子设备；不是网关或没有子设备的 Key 不出现在结果中。列顺序与 {@link GatewayChild} 的构造参数一致。
     * 调用方须保证集合非空，并控制单次数量（参数个数受 PostgreSQL 协议上限约束）。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            <script>
            select g.device_key as gateway_key, c.device_key as child_key, p.product_key
            from device g
            join device c on c.tenant_id = g.tenant_id and c.gateway_device_id = g.id
            join product p on p.id = c.product_id
            where g.device_key in
            <foreach collection="gatewayKeys" item="k" open="(" separator="," close=")">#{k}</foreach>
            order by g.device_key, c.id
            </script>
            """)
    List<GatewayChild> findChildren(@Param("gatewayKeys") Collection<String> gatewayKeys);
}
