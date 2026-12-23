package dev.conduit.server.apikey;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.Instant;

/**
 * API 密钥（表 api_key，V31，带 tenant_id，受租户拦截器过滤，V0.7-A spec 第 4 节）。
 * 密钥行不物理删除（吊销即 REVOKED），随用户、租户级联删除。
 */
@Data
@TableName("api_key")
public class ApiKey {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long userId;
    /** 公开标识，出现在密钥文本与界面。 */
    private String keyId;
    /** SHA-256(secret) 小写十六进制；不对外返回、不记日志（排除在 toString 之外）。 */
    @ToString.Exclude
    private String secretHash;
    private String name;
    private ApiKeyAccess access;
    /** 每秒请求数上限（1～1000）。 */
    private Integer rateLimit;
    /** ACTIVE / REVOKED。 */
    private String status;
    /** 空 = 不过期。 */
    private Instant expiresAt;
    private Instant createdAt;
    private String createdByName;
    private Instant lastUsedAt;
    private String lastUsedIp;
    private Instant revokedAt;
    private String revokedByName;
}
