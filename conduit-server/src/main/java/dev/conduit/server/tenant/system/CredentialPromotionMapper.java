package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.OffsetDateTime;

/**
 * 系统模式下的待生效密钥提升（CredentialPromotion 专用）。MQTT 鉴权没有租户上下文，按身份缓存给出的可信
 * tenant_id + device_key 定位设备；每条语句都显式带 tenant_id 或设备 id。
 * 锁顺序：先 {@link #lockDevice} 锁设备行，再改轮换行。
 */
@Mapper
public interface CredentialPromotionMapper {

    /**
     * 锁住的设备行中鉴权复核需要的列（含哈希，只在内存中比较，不得记日志）。
     *
     * @param tenantStatus 所属租户状态
     */
    record LockedDevice(Long id, String status, String tenantStatus, String secretHash, String secretSalt,
                        String pendingSecretHash, String pendingSecretSalt, String pendingRotationId) {
    }

    /** 按租户与 deviceKey 锁住设备行（{@code for update of d}）；不存在返回 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select d.id, d.status, t.status as tenant_status, d.secret_hash, d.secret_salt,
                   d.pending_secret_hash, d.pending_secret_salt, d.pending_rotation_id
              from device d
              join tenant t on t.id = d.tenant_id
             where d.tenant_id = #{tenantId} and d.device_key = #{deviceKey}
               for update of d
            """)
    LockedDevice lockDevice(@Param("tenantId") long tenantId, @Param("deviceKey") String deviceKey);

    /**
     * 把进行中（PENDING / ACKED）且未过期（{@code expires_at > at}）的轮换记为 COMPLETED；
     * 过期但尚未被清扫的轮换不能完成，待生效密钥按错误口令处理。
     *
     * @return 更新行数；0 表示该轮换已不在进行中或已过期
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update device_credential_rotation
               set state = 'COMPLETED', completed_at = #{at}
             where id = #{rotationId} and tenant_id = #{tenantId} and device_id = #{deviceId}
               and state in ('PENDING', 'ACKED') and expires_at > #{at}
            """)
    int completeRotation(@Param("tenantId") long tenantId, @Param("deviceId") long deviceId,
                         @Param("rotationId") String rotationId, @Param("at") OffsetDateTime at);

    /**
     * 待生效密钥写为当前密钥、清空待生效列、写 secret_updated_at。条件要求待生效列仍属该轮换。
     *
     * @return 更新行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Update("""
            update device
               set secret_hash = pending_secret_hash, secret_salt = pending_secret_salt,
                   pending_secret_hash = null, pending_secret_salt = null, pending_rotation_id = null,
                   secret_updated_at = #{at}, updated_at = #{at}
             where id = #{deviceId} and tenant_id = #{tenantId} and pending_rotation_id = #{rotationId}
            """)
    int promotePending(@Param("tenantId") long tenantId, @Param("deviceId") long deviceId,
                       @Param("rotationId") String rotationId, @Param("at") OffsetDateTime at);
}
