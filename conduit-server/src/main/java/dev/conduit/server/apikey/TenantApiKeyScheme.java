package dev.conduit.server.apikey;

import dev.conduit.server.authorization.PermissionGateFilter;
import jakarta.servlet.http.HttpServletRequest;

/**
 * 租户密钥 {@code cdk_} 的规则（V0.7-A）：范围为 {@link OpenApiCatalog} 加文档地址；读写判定同 {@link PermissionGateFilter#isRead}，
 * 另允许只读密钥预览批量任务。
 */
record TenantApiKeyScheme(ApiKeyAuthenticator authenticator) implements ApiKeyScheme {

    private static final String BATCH_PREVIEW = "/api/v1/batch-jobs/preview";
    /** 配置导入预览：在事务里试做一遍再撤销，不留改动，只读密钥可用。 */
    private static final String CONFIG_PREVIEW = "/api/v1/config-import/preview";

    @Override
    public String prefix() {
        return ApiKeyTokens.PREFIX;
    }

    @Override
    public ApiKeyAuthenticator.Result authenticate(String token, String clientIp) {
        return authenticator.authenticate(token, clientIp);
    }

    @Override
    public void touch(long apiKeyId, String ip) {
        authenticator.touch(apiKeyId, ip);
    }

    @Override
    public boolean allows(HttpServletRequest request) {
        String path = request.getRequestURI();
        return OpenApiCatalog.DOC_PATH.equals(path) || OpenApiCatalog.allows(path);
    }

    @Override
    public boolean readOnlyAllows(HttpServletRequest request) {
        return PermissionGateFilter.isRead(request)
                || "POST".equals(request.getMethod()) && (BATCH_PREVIEW.equals(request.getRequestURI())
                || CONFIG_PREVIEW.equals(request.getRequestURI()));
    }

    @Override
    public String requestsMetric() {
        return "conduit.api.requests";
    }
}
