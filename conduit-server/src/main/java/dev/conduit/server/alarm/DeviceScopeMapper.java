package dev.conduit.server.alarm;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 设备到项目、站点、站点时区与设备 / 租户状态的一次关联查询，受租户拦截器过滤（须在租户上下文中调用；
 * {@code tenant} 是平台级表，不加租户条件）。
 */
@Mapper
public interface DeviceScopeMapper {

    /** 一行关联结果。 */
    record Row(long deviceId, long projectId, long siteId, String timezone, String deviceStatus,
               String tenantStatus, String name) {
    }

    /** 按 deviceKey 查设备所在站点与状态；设备不存在返回 null。 */
    @Select("""
            select d.id as device_id, s.project_id as project_id, s.id as site_id, s.timezone as timezone,
                   d.status as device_status, t.status as tenant_status, d.name as name
              from device d join site s on s.id = d.site_id and s.tenant_id = d.tenant_id
                            join tenant t on t.id = d.tenant_id
             where d.device_key = #{deviceKey}
            """)
    Row find(@Param("deviceKey") String deviceKey);
}
