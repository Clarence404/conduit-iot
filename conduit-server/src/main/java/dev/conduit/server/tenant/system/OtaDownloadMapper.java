package dev.conduit.server.tenant.system;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;

/**
 * 系统模式下按升级 id 查下载所需的信息（固件令牌下载专用，须经 {@code TenantContext.callAsSystem("ota-download", …)} 调用）。
 * 下载请求只带升级 id 与令牌、没有 JWT，事先不知道租户；查出的 tenant_id 是此后读取固件块时唯一采用的租户。
 * 包信息经组合外键 (tenant_id, package_id) 关联，必然与升级同租户。
 */
@Mapper
public interface OtaDownloadMapper {

    /**
     * 下载目标。
     *
     * @param tenantId     升级所属租户
     * @param tokenHash    令牌的 SHA-256 小写十六进制（只用于常量时间比较，禁止记日志）
     * @param state        升级状态
     * @param expiresAt    升级有效期截止
     * @param deviceStatus 设备状态
     * @param tenantStatus 租户状态（停用租户的设备不得下载）
     * @param packageId    固件包 id；包已删除为 null
     * @param size         包大小（字节）；包已删除为 0
     * @param sha256       包的 SHA-256；包已删除为 null
     */
    record DownloadTarget(long tenantId, String tokenHash, String state, OffsetDateTime expiresAt,
                          String deviceStatus, String tenantStatus, Long packageId, long size, String sha256) {
    }

    /** 按升级 id 跨租户查下载目标；不存在返回 null。 */
    @InterceptorIgnore(tenantLine = "true", dataPermission = "true")
    @Select("""
            select u.tenant_id as tenantId, u.token_hash as tokenHash, u.state, u.expires_at as expiresAt,
                   d.status as deviceStatus, t.status as tenantStatus, p.id as packageId,
                   coalesce(p.size_bytes, 0) as size, p.sha256
              from device_ota_upgrade u
              join device d on d.tenant_id = u.tenant_id and d.id = u.device_id
              join tenant t on t.id = u.tenant_id
              left join ota_package p on p.tenant_id = u.tenant_id and p.id = u.package_id
             where u.id = #{id}
            """)
    DownloadTarget findForDownload(@Param("id") String upgradeId);
}
