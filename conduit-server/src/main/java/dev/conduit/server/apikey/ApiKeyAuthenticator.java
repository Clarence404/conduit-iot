package dev.conduit.server.apikey;

import dev.conduit.server.auth.AppUser;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.tenant.Tenant;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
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
 * API 密钥校验（V0.7-A spec 5.2）：每次请求按 keyId 一次 SQL（join 用户与租户）回源 PostgreSQL，不缓存，吊销与停用下一请求即生效。
 * <p>此时请求尚未绑定租户，属于认证阶段的平台级读取：与 {@code UserSessionRegistry.valid} 相同，直接用 {@link JdbcTemplate}，
 * 不经 MyBatis-Plus 租户拦截器、不进入系统模式、不记每次 INFO（认证例外）。
 * <p>判定顺序：格式 → 存在 → 未吊销 → 未过期（数据库时间）→ 用户启用 → 租户启用 → secret 哈希相等。任一不满足都只返回
 * {@link Failed}，调用方一律 401 不区分原因；原因只进指标 {@code conduit.api.auth{result}}，每个原因的 WARN 每分钟最多一条，
 * 只记清洗过的 keyId 与来源 IP，绝不记 secret、哈希或请求头。
 */
@Component
public class ApiKeyAuthenticator {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticator.class);

    /** 指标 {@code conduit.api.auth} 的全部 result 取值，启动时全部注册。 */
    static final List<String> RESULTS = List.of("ok", "malformed", "not_found", "revoked", "expired",
            "user_disabled", "tenant_disabled", "bad_secret");

    private static final String LOOKUP = """
            select k.id, k.user_id, k.tenant_id, k.status as key_status,
                   (k.expires_at is null or k.expires_at > now()) as unexpired,
                   u.status as user_status, u.username, u.role, u.must_change_password, u.authz_version,
                   t.status as tenant_status, k.secret_hash, k.access, k.rate_limit,
                   (k.last_used_at is not null and k.last_used_at >= now() - interval '60 seconds') as recently_used
            from api_key k
            join app_user u on u.id = k.user_id and u.tenant_id = k.tenant_id
            join tenant t on t.id = k.tenant_id
            where k.key_id = ?
            """;

    private static final String TOUCH = """
            update api_key set last_used_at = now(), last_used_ip = ?
            where id = ? and (last_used_at is null or last_used_at < now() - interval '60 seconds')
            """;

    /** 校验结果。 */
    public sealed interface Result permits Ok, Failed {
    }

    /**
     * 校验通过。
     *
     * @param principal    密钥所属用户的身份（无会话 id、无代入，改密码标记与授权版本取库中值）
     * @param caller       密钥本身的信息
     * @param recentlyUsed 认证查询读到的 {@code last_used_at} 距今不足 60 秒（数据库时间）：调用方据此跳过 {@link #touch}，
     *                     高频调用的密钥不再每次多一条 UPDATE
     */
    public record Ok(AuthPrincipal principal, ApiKeyCaller caller, boolean recentlyUsed) implements Result {

        /** 未记录近期使用（测试与需要强制更新时用）。 */
        public Ok(AuthPrincipal principal, ApiKeyCaller caller) {
            this(principal, caller, false);
        }
    }

    /**
     * 校验失败。
     *
     * @param reason 指标 result 取值（{@link #RESULTS} 中除 ok 外的一个），不得出现在响应中
     */
    public record Failed(String reason) implements Result {
    }

    private record Row(long id, long userId, long tenantId, String keyStatus, boolean unexpired, String userStatus,
                       String username, String role, boolean mustChangePassword, long authzVersion,
                       String tenantStatus, String secretHash, String access, int rateLimit,
                       boolean recentlyUsed) {
    }

    private final JdbcTemplate jdbc;
    private final Map<String, Counter> counters;
    private final ThrottledWarn warn;

    public ApiKeyAuthenticator(JdbcTemplate jdbc, MeterRegistry meters, Clock clock) {
        this.jdbc = jdbc;
        this.counters = RESULTS.stream().collect(Collectors.toUnmodifiableMap(r -> r,
                r -> Counter.builder("conduit.api.auth").description("API 密钥认证结果").tag("result", r)
                        .register(meters)));
        this.warn = new ThrottledWarn(clock);
    }

    /**
     * 校验一把密钥。
     *
     * @param token    {@code Authorization} 头去掉 {@code "Bearer "} 之后的值（应以 {@code cdk_} 开头）
     * @param clientIp 来源 IP（只用于失败日志）
     * @return {@link Ok} 或 {@link Failed}；数据库异常向上抛出（由过滤器链按 500 处理）
     */
    public Result authenticate(String token, String clientIp) {
        Optional<ApiKeyTokens.Parsed> parsed = ApiKeyTokens.parse(token);
        if (parsed.isEmpty()) {
            return fail("malformed", rawKeyId(token), clientIp);
        }
        String keyId = parsed.get().keyId();
        List<Row> rows = jdbc.query(LOOKUP, (rs, i) -> new Row(rs.getLong("id"), rs.getLong("user_id"),
                rs.getLong("tenant_id"), rs.getString("key_status"), rs.getBoolean("unexpired"),
                rs.getString("user_status"), rs.getString("username"), rs.getString("role"),
                rs.getBoolean("must_change_password"), rs.getLong("authz_version"), rs.getString("tenant_status"),
                rs.getString("secret_hash"), rs.getString("access"), rs.getInt("rate_limit"),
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
        if (!Tenant.ACTIVE.equals(row.tenantStatus())) {
            return fail("tenant_disabled", keyId, clientIp);
        }
        if (!ApiKeyTokens.matches(parsed.get().secret(), row.secretHash() == null ? null : row.secretHash().trim())) {
            return fail("bad_secret", keyId, clientIp);
        }
        counters.get("ok").increment();
        AuthPrincipal principal = new AuthPrincipal(row.userId(), row.tenantId(), row.username(), row.role(), null,
                row.mustChangePassword(), null, row.authzVersion());
        return new Ok(principal, new ApiKeyCaller(row.id(), keyId, row.tenantId(),
                ApiKeyAccess.valueOf(row.access()), row.rateLimit()), row.recentlyUsed());
    }

    /**
     * 记录最后使用时间与来源 IP：距上次记录不足 60 秒（数据库时间）时不写。调用方先按 {@link Ok#recentlyUsed()} 跳过
     * 大多数调用，带条件的 UPDATE 只作多实例并发时的兜底。同步执行，失败只记 WARN（每分钟一条），不影响请求。
     */
    public void touch(long apiKeyId, String ip) {
        try {
            jdbc.update(TOUCH, ip, apiKeyId);
        } catch (DataAccessException e) {
            if (warn.tryAcquire("touch")) {
                log.warn("API key last-used update failed: apiKeyId={} error={}", apiKeyId, e.getClass().getSimpleName());
            }
        }
    }

    private Result fail(String reason, String keyIdForLog, String clientIp) {
        counters.get(reason).increment();
        if (warn.tryAcquire(reason)) {
            log.warn("API key authentication failed: reason={} keyId={} ip={}", reason,
                    ApiKeyTokens.safeKeyIdForLog(keyIdForLog), clientIp);
        }
        return new Failed(reason);
    }

    /** 格式不对的文本里「cdk_ 之后到下一个下划线」的部分，只用于日志（再经 safeKeyIdForLog 截断与清洗）。 */
    private static String rawKeyId(String token) {
        if (token == null || !token.startsWith(ApiKeyTokens.PREFIX)) {
            return "";
        }
        String rest = token.substring(ApiKeyTokens.PREFIX.length());
        int end = rest.indexOf('_');
        return end < 0 ? rest : rest.substring(0, end);
    }
}
