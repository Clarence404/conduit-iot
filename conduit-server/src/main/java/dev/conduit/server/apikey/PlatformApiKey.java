package dev.conduit.server.apikey;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.Instant;

/**
 * 平台密钥（表 platform_api_key，V33，没有租户、不受租户拦截器过滤，spec 第 10 节）。
 * 不物理删除（吊销即 REVOKED），随创建人删除级联；有效期必填且不超过 90 天。
 */
@Data
@TableName("platform_api_key")
public class PlatformApiKey {
    @TableId(type = IdType.AUTO)
    private Long id;
    /** 创建人（平台管理员）；密钥以他的身份调用。 */
    private Long userId;
    private String keyId;
    /** SHA-256(secret) 小写十六进制；不对外返回、不记日志（排除在 toString 之外）。 */
    @ToString.Exclude
    private String secretHash;
    private String name;
    private ApiKeyAccess access;
    /** 每秒请求数上限（1～50）。 */
    private Integer rateLimit;
    /** ACTIVE / REVOKED。 */
    private String status;
    private Instant expiresAt;
    private Instant createdAt;
    private String createdByName;
    private Instant lastUsedAt;
    private String lastUsedIp;
    private Instant revokedAt;
    private String revokedByName;
}
