package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import dev.conduit.server.device.DeviceIdentity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * 系统模式下跨租户按全局 deviceKey 查询可信设备身份。
 * 密钥只选出校验值 {@code hex(SHA-256(哈希))}（在 SQL 中计算，与 {@code SecretHasher.verifier} 一致），不选出哈希本身，
 * 身份缓存因此只存校验值；待生效密钥同理，列为 null 时校验值也为 null。
 */
@Mapper
public interface DeviceIdentityMapper {

    /** 联查产品和租户状态；设备不存在返回 null。 */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            select d.id as device_id, d.device_key, d.tenant_id, d.status,
                   encode(sha256(convert_to(d.secret_hash, 'UTF8')), 'hex') as secret_verifier,
                   d.secret_salt, p.product_key, t.status as tenant_status,
                   encode(sha256(convert_to(d.pending_secret_hash, 'UTF8')), 'hex') as pending_verifier,
                   d.pending_secret_salt as pending_salt, d.pending_rotation_id,
                   d.gateway_device_id, p.http_offline_minutes
            from device d
            join product p on p.id = d.product_id
            join tenant t on t.id = d.tenant_id
            where d.device_key = #{deviceKey}
            """)
    DeviceIdentity findIdentity(@Param("deviceKey") String deviceKey);

    /**
     * 批量版 {@link #findIdentity}：按一组 deviceKey 联查，不存在的设备不出现在结果中，结果无序。
     * 调用方须保证集合非空，并控制单次数量（参数个数受 PostgreSQL 协议上限 65535 约束）。
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            <script>
            select d.id as device_id, d.device_key, d.tenant_id, d.status,
                   encode(sha256(convert_to(d.secret_hash, 'UTF8')), 'hex') as secret_verifier,
                   d.secret_salt, p.product_key, t.status as tenant_status,
                   encode(sha256(convert_to(d.pending_secret_hash, 'UTF8')), 'hex') as pending_verifier,
                   d.pending_secret_salt as pending_salt, d.pending_rotation_id,
                   d.gateway_device_id, p.http_offline_minutes
            from device d
            join product p on p.id = d.product_id
            join tenant t on t.id = d.tenant_id
            where d.device_key in
            <foreach collection="deviceKeys" item="k" open="(" separator="," close=")">#{k}</foreach>
            </script>
            """)
    List<DeviceIdentity> findIdentities(@Param("deviceKeys") Collection<String> deviceKeys);
}
