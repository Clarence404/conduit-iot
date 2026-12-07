package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/**
 * 系统模式下跨租户的 OTA 升级超时清扫与保留期清理（OtaUpgradeSweeper 专用，须经
 * {@code TenantContext.callAsSystemQuietly("ota-sweep", …)} 调用）。每条超时语句都是带源状态条件的单条 UPDATE，
 * 子查询以 {@code limit} 限定每轮条数并 {@code for update skip locked}，多个 server 实例并行执行时每条只改一次、互不等待。
 * 只改升级行、不碰设备行，不涉及「设备行 → 升级行」的锁顺序。另删除过期未保存的暂存固件包（只锁包行）。
 */
@Mapper
public interface OtaSweepMapper {

    /**
     * 确认超时：NOTIFIED 且通知早于 ackDeadline（这段时间没有任何进度）→ TIMED_OUT(NO_ACK)，写 finished_at。
     * 按通知时刻升序最多 limit 条。
     *
     * @param ackDeadline {@code now − ack-timeout}
     * @return 更新行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update device_ota_upgrade
               set state = 'TIMED_OUT', reason = 'NO_ACK', finished_at = #{now}
             where state = 'NOTIFIED'
               and id in (select id from device_ota_upgrade
                           where state = 'NOTIFIED' and notified_at < #{ackDeadline}
                           order by notified_at
                           limit #{limit}
                           for update skip locked)
            """)
    int timeOutNoAck(@Param("ackDeadline") OffsetDateTime ackDeadline, @Param("now") OffsetDateTime now,
                     @Param("limit") int limit);

    /**
     * 结果超时：NOTIFIED / IN_PROGRESS 且已过有效期（{@code expires_at <= now}）→ TIMED_OUT(NO_RESULT)，写 finished_at。
     * 按有效期升序最多 limit 条。
     *
     * @return 更新行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update device_ota_upgrade
               set state = 'TIMED_OUT', reason = 'NO_RESULT', finished_at = #{now}
             where state in ('NOTIFIED', 'IN_PROGRESS')
               and id in (select id from device_ota_upgrade
                           where state in ('NOTIFIED', 'IN_PROGRESS') and expires_at <= #{now}
                           order by expires_at
                           limit #{limit}
                           for update skip locked)
            """)
    int timeOutNoResult(@Param("now") OffsetDateTime now, @Param("limit") int limit);

    /**
     * 删除创建早于 cutoff 的终态升级记录（SUCCEEDED / FAILED / CANCELLED / TIMED_OUT；进行中的不删）。
     *
     * @return 删除的行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from device_ota_upgrade
             where created_at < #{cutoff} and state in ('SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
            """)
    int purgeTerminalBefore(@Param("cutoff") OffsetDateTime cutoff);

    /**
     * 删除创建早于 cutoff 仍未保存的暂存固件包（选中即上传后没有保存），最多 limit 个，块级联删除。
     * 正在被保存的行已被锁住并改为 READY：删除等锁后按条件重新判断，不会删掉刚保存的包；skip locked 让清扫不等待。
     *
     * @return 删除的包数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from ota_package
             where state = 'STAGED'
               and id in (select id from ota_package
                           where state = 'STAGED' and created_at < #{cutoff}
                           order by created_at
                           limit #{limit}
                           for update skip locked)
            """)
    int purgeStagedBefore(@Param("cutoff") OffsetDateTime cutoff, @Param("limit") int limit);
}
