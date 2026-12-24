package dev.conduit.server.apikey;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 一类 API 密钥的认证规则，由 {@link ApiKeyAuthFilter} 按密钥文本前缀选用：租户密钥 {@code cdk_}（{@link TenantApiKeyScheme}）与
 * 平台密钥 {@code cdp_}（{@link PlatformApiKeyAuthenticator}）。限流、审计、错误码与异常处理由过滤器统一完成，两类密钥只在这里不同。
 */
public interface ApiKeyScheme {

    /** 密钥文本前缀（含下划线）。 */
    String prefix();

    /** 校验密钥文本（{@code Authorization} 头去掉 {@code "Bearer "} 之后的值）；回源失败时抛出运行时异常。 */
    ApiKeyAuthenticator.Result authenticate(String token, String clientIp);

    /** 记录最后使用时间与来源 IP；失败不抛异常。 */
    void touch(long apiKeyId, String ip);

    /** 该请求是否在这类密钥的开放范围内（含文档地址）。 */
    boolean allows(HttpServletRequest request);

    /** 只读密钥能否发这个请求。 */
    boolean readOnlyAllows(HttpServletRequest request);

    /** 已认证请求结果的计数器名（标签 result）。 */
    String requestsMetric();
}
