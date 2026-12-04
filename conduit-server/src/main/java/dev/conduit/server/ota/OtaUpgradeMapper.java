package dev.conduit.server.ota;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/**
 * 升级记录的 MyBatis-Plus Mapper，受租户拦截器过滤。调用方须先经受范围过滤的设备查询拿到 device_id，
 * 或在 {@code TenantContext.callAs} 中以可信 tenant_id 访问。跨租户访问（下载、清扫）另放 {@code tenant.system}。
 */
@Mapper
public interface OtaUpgradeMapper extends BaseMapper<OtaUpgrade> {

    /** 是否有进行中（NOTIFIED / IN_PROGRESS）的升级引用该固件包（删除包前检查）。 */
    @Select("""
            select count(*) > 0 from device_ota_upgrade
             where package_id = #{packageId} and state in ('NOTIFIED', 'IN_PROGRESS')
            """)
    boolean existsActiveForPackage(@Param("packageId") long packageId);

    /** 设备进行中（NOTIFIED / IN_PROGRESS）的升级 id；没有时返回 null。 */
    @Select("select id from device_ota_upgrade where device_id = #{deviceId} and state in ('NOTIFIED', 'IN_PROGRESS')")
    String findActiveId(@Param("deviceId") long deviceId);

    /**
     * 结束一次进行中（NOTIFIED / IN_PROGRESS）的升级：写终态、原因与 finished_at。带源状态条件，已结束的不改。
     *
     * @return 更新行数（0 = 升级已结束或不存在）
     */
    @Update("""
            update device_ota_upgrade set state = #{state}, reason = #{reason}, finished_at = #{at}
             where id = #{id} and state in ('NOTIFIED', 'IN_PROGRESS')
            """)
    int finishActive(@Param("id") String id, @Param("state") String state, @Param("reason") String reason,
                     @Param("at") OffsetDateTime at);
}
