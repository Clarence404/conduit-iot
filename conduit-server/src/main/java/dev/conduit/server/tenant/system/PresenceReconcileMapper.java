package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 核对在线状态时跨租户列出设备（须经 {@code TenantContext.callAsSystemQuietly("presence-reconcile", …)} 调用），只读。
 */
@Mapper
public interface PresenceReconcileMapper {

    /**
     * 一台要核对的设备。
     *
     * @param id         设备 id，用作分页游标
     * @param deviceKey  设备 Key
     * @param productKey 产品 Key
     */
    record Candidate(long id, String deviceKey, String productKey) {
    }

    /** 按 id 升序取启用中的设备（所属租户也启用），从 afterId 之后开始。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select d.id as id, d.device_key as deviceKey, p.product_key as productKey
              from device d
              join product p on p.id = d.product_id and p.tenant_id = d.tenant_id
              join tenant t on t.id = d.tenant_id
             where d.status = 'ENABLED' and t.status = 'ACTIVE' and d.id > #{afterId}
             order by d.id
             limit #{limit}
            """)
    List<Candidate> page(@Param("afterId") long afterId, @Param("limit") int limit);
}
