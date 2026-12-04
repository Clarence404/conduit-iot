package dev.conduit.server.ota;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import dev.conduit.server.ota.OtaInformHandler.InformItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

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

    /**
     * 进度推进：仍处于 fromState（NOTIFIED / IN_PROGRESS）的升级改为 IN_PROGRESS，写 step 与 progress_at；
     * percent 取新旧较大者（{@code greatest} 忽略 null：不带 percent 的进度不清空已有值，百分比不回退）。
     *
     * @return 更新行数；0 表示状态已变（乐观并发落空）
     */
    @Update("""
            update device_ota_upgrade
               set state = 'IN_PROGRESS', step = #{step}, percent = greatest(percent, #{percent,jdbcType=INTEGER}),
                   progress_at = #{at}
             where id = #{id} and state = #{fromState}
            """)
    int markProgress(@Param("id") String id, @Param("fromState") String fromState, @Param("step") String step,
                     @Param("percent") Integer percent, @Param("at") OffsetDateTime at);

    /**
     * 设备报失败：仍处于 fromState 的升级改为 FAILED，写 step、percent（新值较大时）、设备 code / message、progress_at 与 finished_at。
     *
     * @return 更新行数；0 表示状态已变（乐观并发落空）
     */
    @Update("""
            update device_ota_upgrade
               set state = 'FAILED', step = 'FAILED', percent = greatest(percent, #{percent,jdbcType=INTEGER}),
                   device_code = #{code}, device_message = #{message,jdbcType=VARCHAR},
                   progress_at = #{at}, finished_at = #{at}
             where id = #{id} and state = #{fromState}
            """)
    int markFailed(@Param("id") String id, @Param("fromState") String fromState,
                   @Param("percent") Integer percent, @Param("code") int code, @Param("message") String message,
                   @Param("at") OffsetDateTime at);

    /**
     * 一条语句更新一批设备的固件版本，只改版本<b>确实变化</b>的设备（同版本的重复 inform 不写库、{@code firmware_changed_at} 不变）。
     * 受租户拦截器过滤（追加 {@code d.tenant_id}）；items 须属于当前租户、同一设备只出现一次、非空。
     *
     * @return 实际更新的设备数
     */
    @Update("""
            <script>
            update device d
               set firmware_version = v.version, firmware_changed_at = #{at}
              from (values
                    <foreach collection="items" item="i" separator=",">(cast(#{i.deviceId} as bigint), cast(#{i.version} as varchar))</foreach>
                   ) as v(device_id, version)
             where d.id = v.device_id and d.firmware_version is distinct from v.version
            </script>
            """)
    int updateFirmwareVersions(@Param("items") List<InformItem> items, @Param("at") OffsetDateTime at);

    /**
     * 一条语句把本批 inform 设备中「目标版本等于上报版本」的升级改为 SUCCEEDED：NOTIFIED / IN_PROGRESS，以及尚未被改写过、
     * 且是该设备最新一次升级的 TIMED_OUT（{@code late_result} 置 true）。之后又发起过升级的旧 TIMED_OUT 不改写：上报的
     * 版本可能来自后一次升级，不能证明旧的那次成功。受租户拦截器过滤（追加 {@code u.tenant_id}）；items 要求同
     * {@link #updateFirmwareVersions}。用 select 执行 {@code update … returning} 取回被改写的行。
     *
     * @return 被改为 SUCCEEDED 的升级；{@code lateResult} 为 true 即改写前为 TIMED_OUT
     */
    @Select("""
            <script>
            update device_ota_upgrade u
               set state = 'SUCCEEDED', finished_at = #{at}, late_result = (u.state = 'TIMED_OUT')
              from (values
                    <foreach collection="items" item="i" separator=",">(cast(#{i.deviceId} as bigint), cast(#{i.version} as varchar))</foreach>
                   ) as v(device_id, version)
             where u.device_id = v.device_id and u.target_version = v.version
               and (u.state in ('NOTIFIED', 'IN_PROGRESS')
                    or (u.state = 'TIMED_OUT' and not u.late_result
                        and not exists (select 1 from device_ota_upgrade n
                                         where n.device_id = u.device_id and n.created_at > u.created_at)))
            returning u.id, u.device_id as deviceId, u.late_result as lateResult
            </script>
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    List<InformSuccess> succeedByInform(@Param("items") List<InformItem> items, @Param("at") OffsetDateTime at);

    /**
     * {@link #succeedByInform} 改写的一行。
     *
     * @param id         升级 id
     * @param deviceId   设备 id
     * @param lateResult 改写前是否为 TIMED_OUT（结果未知后到的成功）
     */
    record InformSuccess(String id, long deviceId, boolean lateResult) {
    }
}
