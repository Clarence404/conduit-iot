package dev.conduit.server.apikey;

import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 平台密钥 {@code cdp_} 的校验与规则（spec 第 5 节）。每次请求按 keyId 一次 SQL 回源，不缓存：吊销、过期、创建人停用、
 * 改角色或删除，下一请求即生效。与 {@link ApiKeyAuthenticator} 同属认证例外，直接用 {@link JdbcTemplate}。
 * <p>判定顺序：格式 → 存在 → 未吊销 → 未过期（数据库时间）→ 创建人启用 → 创建人仍是没有租户的平台管理员 → secret 相等。
 * 失败一律 401 不区分原因，原因只进指标 {@code conduit.api.platform.auth{result}} 与限频 WARN（只记清洗过的 keyId 与 IP）。
 * <p>通过后的身份是创建人本人（{@code PLATFORM_ADMIN}、没有租户、没有会话与代入）。
 */
@Component
public class PlatformApiKeyAuthenticator implements ApiKeyScheme {

    private static final Logger log = LoggerFactory.getLogger(PlatformApiKeyAuthenticator.class);

    /** 指标 result 的全部取值，启动时全部注册。 */
    static final List<String> RESULTS = List.of("ok", "malformed", "not_found", "revoked", "expired",
            "user_disabled", "not_platform_admin", "bad_secret");

    private static final String LOOKUP = """
            select k.id, k.user_id, k.status as key_status, k.expires_at > now() as unexpired, k.secret_hash, k.access,
                   k.rate_limit, u.status as user_status, u.username, u.role, u.tenant_id, u.must_change_password,
                   u.authz_version,
                   (k.last_used_at is not null and k.last_used_at >= now() - interval '60 seconds') as recently_used
            from platform_api_key k
            join app_user u on u.id = k.user_id
            where k.key_id = ?
            """;

    private static final String TOUCH = """
            update platform_api_key set last_used_at = now(), last_used_ip = ?
            where id = ? and (last_used_at is null or last_used_at < now() - interval '60 seconds')
            """;

    private record Row(long id, long userId, String keyStatus, boolean unexpired, String secretHash, String access,
                       int rateLimit, String userStatus, String username, String role, boolean hasTenant,
                       boolean mustChangePassword, long authzVersion, boolean recentlyUsed) {
        /** 不在 toString 中输出哈希。 */
        @Override
        public String toString() {
            return "Row[id=" + id + "]";
        }
    }

    private final JdbcTemplate jdbc;
    private final Map<String, Counter> counters;
    private final ThrottledWarn warn;

    public PlatformApiKeyAuthenticator(JdbcTemplate jdbc, MeterRegistry meters, Clock clock) {
        this.jdbc = jdbc;
        this.counters = RESULTS.stream().collect(Collectors.toUnmodifiableMap(r -> r,
                r -> Counter.builder("conduit.api.platform.auth").description("平台密钥认证结果").tag("result", r)
                        .register(meters)));
        this.warn = new ThrottledWarn(clock);
    }

    @Override
    public String prefix() {
        return ApiKeyTokens.PLATFORM_PREFIX;
    }

    @Override
    public ApiKeyAuthenticator.Result authenticate(String token, String clientIp) {
        Optional<ApiKeyTokens.Parsed> parsed = ApiKeyTokens.parsePlatform(token);
        if (parsed.isEmpty()) {
            return fail("malformed", "", clientIp);
        }
        String keyId = parsed.get().keyId();
        List<Row> rows = jdbc.query(LOOKUP, (rs, i) -> new Row(rs.getLong("id"), rs.getLong("user_id"),
                rs.getString("key_status"), rs.getBoolean("unexpired"), rs.getString("secret_hash"),
                rs.getString("access"), rs.getInt("rate_limit"), rs.getString("user_status"),
                rs.getString("username"), rs.getString("role"), rs.getObject("tenant_id") != null,
                rs.getBoolean("must_change_password"), rs.getLong("authz_version"),
                rs.getBoolean("recently_used")), keyId);
        if (rows.isEmpty()) {
            return fail("not_found", keyId, clientIp);
        }
        Row row = rows.get(0);
        if (!"ACTIVE".equals(row.keyStatus())) {
            return fail("revoked", keyId, clientIp);
        }
        if (!row.unexpired()) {
            return fail("expired", keyId, clientIp);
        }
        if (!AppUser.ACTIVE.equals(row.userStatus())) {
            return fail("user_disabled", keyId, clientIp);
        }
        if (!Roles.PLATFORM_ADMIN.equals(row.role()) || row.hasTenant()) {
            return fail("not_platform_admin", keyId, clientIp);
        }
        if (!ApiKeyTokens.matches(parsed.get().secret(), row.secretHash() == null ? null : row.secretHash().trim())) {
            return fail("bad_secret", keyId, clientIp);
        }
        counters.get("ok").increment();
        AuthPrincipal principal = new AuthPrincipal(row.userId(), null, row.username(), row.role(), null,
                row.mustChangePassword(), null, row.authzVersion());
        return new ApiKeyAuthenticator.Ok(principal, new ApiKeyCaller(row.id(), keyId, null,
                ApiKeyAccess.valueOf(row.access()), row.rateLimit()), row.recentlyUsed());
    }

    @Override
    public void touch(long apiKeyId, String ip) {
        try {
            jdbc.update(TOUCH, ip, apiKeyId);
        } catch (DataAccessException e) {
            if (warn.tryAcquire("touch")) {
                log.warn("Platform API key last-used update failed: apiKeyId={} error={}", apiKeyId,
                        e.getClass().getSimpleName());
            }
        }
    }

    /** 开放范围：登记表内的平台接口，加两份接口文档（只能 GET / HEAD）。 */
    @Override
    public boolean allows(HttpServletRequest request) {
        String path = request.getRequestURI();
        return PlatformApiCatalog.allows(request.getMethod(), path)
                || readOnlyAllows(request)
                && (PlatformApiCatalog.DOC_PATH.equals(path) || OpenApiCatalog.DOC_PATH.equals(path));
    }

    @Override
    public boolean readOnlyAllows(HttpServletRequest request) {
        return "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
    }

    @Override
    public String requestsMetric() {
        return "conduit.api.platform.requests";
    }

    private ApiKeyAuthenticator.Result fail(String reason, String keyIdForLog, String clientIp) {
        counters.get(reason).increment();
        if (warn.tryAcquire(reason)) {
            log.warn("Platform API key authentication failed: reason={} keyId={} ip={}", reason,
                    ApiKeyTokens.safeKeyIdForLog(keyIdForLog), clientIp);
        }
        return new ApiKeyAuthenticator.Failed(reason);
    }
}
