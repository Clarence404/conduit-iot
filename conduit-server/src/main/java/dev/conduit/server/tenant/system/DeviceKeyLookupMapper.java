package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * 系统模式下跨租户查询 deviceKey 是否已被占用（批量导入的预检专用，须经 {@code TenantContext.callAsSystem} 调用）。
 * 只返回 Key 本身，不返回所属租户：设备 Key 全平台唯一，但不得向其他租户透露占用者。
 */
@Mapper
public interface DeviceKeyLookupMapper {

    /** 给定 Key 中已存在于任意租户的那些；调用方须保证集合非空并控制数量。 */
    @InterceptorIgnore(tenantLine = "true", dataPermission = "true")
    @Select("""
            <script>
            select device_key from device where device_key in
            <foreach collection="keys" item="k" open="(" separator="," close=")">#{k}</foreach>
            </script>
            """)
    List<String> findExisting(@Param("keys") Collection<String> keys);
}
