package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 系统模式下跨租户的凭据轮换过期清扫与保留期清理（CredentialRotationSweeper 专用，须经
 * {@code TenantContext.callAsSystemQuietly("credential-sweep", …)} 调用）。除查询外每条语句都显式带 tenant_id 与源状态条件，
 * 多个 server 实例并行执行也安全。锁顺序：先 {@link #lockDevice} 锁设备行，再改轮换行与待生效列。
 */
@Mapper
public interface CredentialSweepMapper {

    /**
     * 一条到期轮换的定位信息。
     *
     * @param id        轮换 id
     * @param tenantId  租户 id
     * @param deviceId  设备 id
     * @param deviceKey 设备 Key（提交后清身份缓存用）
     * @param state     查询时的状态（PENDING / ACKED），作为条件更新的源状态
     */
    record DueRotation(String id, long tenantId, long deviceId, String deviceKey, String state) {
    }

    /**
     * 到期的轮换：PENDING 且创建早于 ackDeadline（确认超时）或已过有效期；ACKED 且已过有效期。按创建时间升序，最多 limit 条。
     *
     * @param ackDeadline {@code now − ack-timeout}
     * @param now         当前时刻
     * @param limit       每轮最多条数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select r.id, r.tenant_id as tenantId, r.device_id as deviceId, d.device_key as deviceKey, r.state
              from device_credential_rotation r
              join device d on d.id = r.device_id and d.tenant_id = r.tenant_id
             where (r.state = 'PENDING' and (r.created_at < #{ackDeadline} or r.expires_at < #{now}))
                or (r.state = 'ACKED' and r.expires_at < #{now})
             order by r.created_at
             limit #{limit}
            """)
    List<DueRotation> selectDue(@Param("ackDeadline") OffsetDateTime ackDeadline, @Param("now") OffsetDateTime now,
                                @Param("limit") int limit);

    /** 在事务中锁设备行（{@code for update}）；不存在（已删除）返回 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("select id from device where id = #{deviceId} and tenant_id = #{tenantId} for update")
    Long lockDevice(@Param("tenantId") long tenantId, @Param("deviceId") long deviceId);

    /**
     * 把仍处于 fromState 的轮换记为 EXPIRED，写原因与 completed_at。
     *
     * @return 更新行数；0 表示状态已变（已确认、已完成、已取消等）
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update device_credential_rotation
               set state = 'EXPIRED', reason = #{reason}, completed_at = #{now}
             where id = #{id} and tenant_id = #{tenantId} and state = #{fromState}
            """)
    int expire(@Param("tenantId") long tenantId, @Param("id") String id, @Param("fromState") String fromState,
               @Param("reason") String reason, @Param("now") OffsetDateTime now);

    /**
     * 只在设备的待生效密钥仍属于 rotationId 时清空三列待生效列。
     *
     * @return 更新行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update device
               set pending_secret_hash = null, pending_secret_salt = null, pending_rotation_id = null
             where id = #{deviceId} and tenant_id = #{tenantId} and pending_rotation_id = #{rotationId}
            """)
    int clearPendingIfRotation(@Param("tenantId") long tenantId, @Param("deviceId") long deviceId,
                               @Param("rotationId") String rotationId);

    /**
     * 删除创建早于 cutoff 的终态轮换记录（保留期清理；进行中的不删）。
     *
     * @return 删除的行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Delete("""
            delete from device_credential_rotation
             where created_at < #{cutoff} and state not in ('PENDING', 'ACKED')
            """)
    int purgeTerminalBefore(@Param("cutoff") OffsetDateTime cutoff);
}
