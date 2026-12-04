package dev.conduit.server.device;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;

/**
 * Key 保留表的 Mapper。表是平台级的（在 MybatisPlusConfig.TENANT_FREE_TABLES 中），不受租户拦截器过滤，
 * 因此任何租户都能查到全部保留的 Key；调用方只用它判断「是否被保留」，不向用户透露原租户。
 */
@Mapper
public interface DeviceKeyTombstoneMapper {

    /**
     * 从给定 Key 中查出已被保留的那些。调用方须保证集合非空并控制数量（参数个数受 PostgreSQL 协议上限约束）。
     */
    @Select("""
            <script>
            select device_key from device_key_tombstone where device_key in
            <foreach collection="keys" item="k" open="(" separator="," close=")">#{k}</foreach>
            </script>
            """)
    List<String> findReserved(@Param("keys") Collection<String> keys);

    /**
     * 写入保留记录；Key 已存在（重复删除不会发生，防御并发）时忽略。
     *
     * @return 插入行数
     */
    @Insert("""
            insert into device_key_tombstone (device_key, tenant_id, retired_at)
            values (#{deviceKey}, #{tenantId}, #{retiredAt,jdbcType=TIMESTAMP_WITH_TIMEZONE})
            on conflict (device_key) do nothing
            """)
    int insert(@Param("deviceKey") String deviceKey, @Param("tenantId") long tenantId,
               @Param("retiredAt") OffsetDateTime retiredAt);
}
