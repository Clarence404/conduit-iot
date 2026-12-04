package dev.conduit.server.credential;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/**
 * 轮换记录的 MyBatis-Plus Mapper，受租户拦截器过滤（含清空设备待生效列的语句，device 表同样按当前租户过滤）。
 * 调用方须先经受范围过滤的设备查询拿到 device_id，或在 {@code TenantContext.callAs} 中以可信 tenant_id 访问。
 */
@Mapper
public interface CredentialRotationMapper extends BaseMapper<CredentialRotation> {

    /** 设备进行中（PENDING / ACKED）的轮换 id；没有时返回 null。 */
    @Select("select id from device_credential_rotation where device_id = #{deviceId} and state in ('PENDING', 'ACKED')")
    String findActiveId(@Param("deviceId") long deviceId);

    /** 设备行上的 pending_rotation_id（受租户过滤）；没有待生效密钥或设备不可见时为 null。 */
    @Select("select pending_rotation_id from device where id = #{deviceId}")
    String findPendingRotationId(@Param("deviceId") long deviceId);

    /**
     * 把一条进行中的轮换改为终态 toState，写原因与 completed_at。带源状态条件，已结束的记录不改。
     *
     * @return 更新行数
     */
    @Update("""
            update device_credential_rotation
               set state = #{toState}, reason = #{reason,jdbcType=VARCHAR}, completed_at = #{at}
             where id = #{id} and state in ('PENDING', 'ACKED')
            """)
    int finish(@Param("id") String id, @Param("toState") String toState, @Param("reason") String reason,
               @Param("at") OffsetDateTime at);

    /**
     * 清空设备的三列待生效密钥（检查约束要求同空同不空）。
     *
     * @return 更新行数
     */
    @Update("""
            update device
               set pending_secret_hash = null, pending_secret_salt = null, pending_rotation_id = null
             where id = #{deviceId}
            """)
    int clearPending(@Param("deviceId") long deviceId);

    /**
     * 只在设备的待生效密钥仍属于 rotationId 时清空三列待生效列（取消、拒绝、写流失败作废用：轮换可能已被新的轮换取代，
     * 那时待生效列属于新轮换，不能清）。
     *
     * @return 更新行数；0 表示待生效列已不属于该轮换
     */
    @Update("""
            update device
               set pending_secret_hash = null, pending_secret_salt = null, pending_rotation_id = null
             where id = #{deviceId} and pending_rotation_id = #{rotationId}
            """)
    int clearPendingIfRotation(@Param("deviceId") long deviceId, @Param("rotationId") String rotationId);

    /**
     * 写设备的待生效密钥（发起轮换；调用方已锁设备行，并已结束原有的进行中轮换）。哈希与盐只在库中，不得记日志。
     *
     * @return 更新行数
     */
    @Update("""
            update device
               set pending_secret_hash = #{hash}, pending_secret_salt = #{salt}, pending_rotation_id = #{rotationId}
             where id = #{deviceId}
            """)
    int setPending(@Param("deviceId") long deviceId, @Param("hash") String hash, @Param("salt") String salt,
                   @Param("rotationId") String rotationId);

    /**
     * 设备确认已保存新密钥：PENDING → ACKED，写 acked_at 与设备回执。只改 PENDING。
     *
     * @return 更新行数；0 表示已不是 PENDING
     */
    @Update("""
            update device_credential_rotation
               set state = 'ACKED', acked_at = #{at}, device_code = #{code},
                   device_message = #{message,jdbcType=VARCHAR}
             where id = #{id} and state = 'PENDING'
            """)
    int markAcked(@Param("id") String id, @Param("code") int code, @Param("message") String message,
                  @Param("at") OffsetDateTime at);

    /**
     * 设备拒绝（确认 code 非 0）：PENDING → REJECTED，写 completed_at 与设备回执。只改 PENDING。
     *
     * @return 更新行数；0 表示已不是 PENDING
     */
    @Update("""
            update device_credential_rotation
               set state = 'REJECTED', completed_at = #{at}, device_code = #{code},
                   device_message = #{message,jdbcType=VARCHAR}
             where id = #{id} and state = 'PENDING'
            """)
    int markRejected(@Param("id") String id, @Param("code") int code, @Param("message") String message,
                     @Param("at") OffsetDateTime at);
}
