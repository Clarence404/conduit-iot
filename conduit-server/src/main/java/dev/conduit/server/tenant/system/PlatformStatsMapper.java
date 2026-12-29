package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 系统模式下执行平台级跨租户统计与缓存清理查询。 */
@Mapper
public interface PlatformStatsMapper {

    /** 某租户的计数（一行）。 */
    record TenantCount(long tenantId, long n) {
    }

    /** 某租户的一台设备。 */
    record TenantDevice(long tenantId, String deviceKey, String status) {
    }

    /** 某租户的活跃告警数，其中紧急的几条。 */
    record TenantAlarms(long tenantId, long active, long critical) {
    }

    /** 各租户的活跃告警数（没有的不出现）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select tenant_id, count(*) as active, count(*) filter (where severity = 'CRITICAL') as critical "
            + "from alarm where status = 'ACTIVE' group by tenant_id")
    List<TenantAlarms> activeAlarms();

    /** 全平台处于异常状态的推送与转发个数。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select (select count(*) from webhook where enabled and probe_at is not null) "
            + "+ (select count(*) from data_forward where enabled and probe_at is not null)")
    long failingPushes();

    /** 各租户的产品数（没有产品的租户不出现）。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select tenant_id, count(*) as n from product group by tenant_id")
    List<TenantCount> productCounts();

    /** 设备数超过 min 的租户，设备多的在前，最多 max 个。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select tenant_id, count(*) as n from device group by tenant_id having count(*) > #{min} order by n desc limit #{max}")
    List<TenantCount> largeTenants(@Param("min") long min, @Param("max") int max);

    /** 全平台设备及其租户。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select tenant_id, device_key, status from device")
    List<TenantDevice> devices();

    /** 指定租户全部设备的 deviceKey。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select device_key from device where tenant_id = #{tenantId}")
    List<String> deviceKeysOf(@Param("tenantId") long tenantId);
}
