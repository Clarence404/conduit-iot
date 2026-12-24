package dev.conduit.server.apikey;

/**
 * 已认证的 API 密钥调用方（V0.7-A spec 5.2），由 {@link ApiKeyAuthFilter} 放在请求属性 {@link ApiKeyAuthFilter#ATTRIBUTE}，
 * 供限流、审计与文档使用；身份本身（用户、角色、租户）在 Spring Security 上下文的 {@code AuthPrincipal} 中。
 *
 * @param apiKeyId  密钥行 id
 * @param keyId     公开标识（可写日志）
 * @param tenantId  密钥所属租户；平台密钥为 null
 * @param access    访问级别
 * @param rateLimit 每秒请求上限
 */
public record ApiKeyCaller(long apiKeyId, String keyId, Long tenantId, ApiKeyAccess access, int rateLimit) {

    /** 是否为平台密钥（没有租户）。 */
    public boolean platform() {
        return tenantId == null;
    }
}
