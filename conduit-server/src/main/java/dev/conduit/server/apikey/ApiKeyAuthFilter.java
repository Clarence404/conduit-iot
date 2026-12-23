package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.SecurityConfig;
import dev.conduit.server.authorization.PermissionGateFilter;
import dev.conduit.server.tenant.TenantContext;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * API 密钥认证过滤器（V0.7-A spec 5.2）：位于 {@code JwtAuthFilter} 之前，只处理 {@code /api/v1/**} 且 {@code Authorization}
 * 以 {@code Bearer cdk_} 开头的请求；完全跳过固件下载 {@code /api/v1/ota/download/**}（设备升级令牌也是 Bearer + base64url，
 * 可能恰好以 {@code cdk_} 开头）。其他路径不处理，{@code JwtAuthFilter} 也跳过 {@code cdk_} 值，请求按未认证处理。
 * <p>认证通过后以密钥所属用户的身份（权限 {@code ROLE_<角色>}、绑定租户）继续，之后的改密码闸门、shadow 下的路径矩阵、
 * enforce 下的权限网关与 SQL 范围过滤全部照常执行：密钥的权限 = 用户当前权限 ∩ 访问级别 ∩ 开放清单。本过滤器在调用业务之前
 * 依次检查开放清单（403 {@code API_KEY_PATH_NOT_ALLOWED}，文档地址单独放行）与访问级别（只读密钥对写请求 403
 * {@code API_KEY_READ_ONLY}，读写判定同 {@link PermissionGateFilter#isRead}，另允许 {@code POST /api/v1/batch-jobs/preview}）。
 * 两项都通过后才限流（{@link ApiKeyRateLimiter}，403 不消耗额度）：超限 429 {@code RATE_LIMITED} + {@code Retry-After: 1}；
 * 限流头 {@code X-RateLimit-Limit} / {@code X-RateLimit-Remaining} 在调用业务前写入，限流不可用时放行且不带头。
 * <p>认证通过的每个请求（含清单外 / 只读的 403、429 与异常，异常记 500）结束时向 {@link ApiAuditQueue} 提交一条调用记录；
 * 认证失败的 401 与认证不可用的 503 没有可信身份，不审计。
 * <p>不注册为 Spring Bean（避免 Servlet 容器再注册一次、执行两遍），由 {@code SecurityConfig} 构造并挂进 Security 过滤链。
 */
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    /** 请求属性名：已认证的 {@link ApiKeyCaller}。 */
    public static final String ATTRIBUTE = ApiKeyCaller.class.getName();

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthFilter.class);
    private static final String API_ROOT = "/api/v1/";
    private static final String OTA_DOWNLOAD = "/api/v1/ota/download/";
    private static final String BEARER_KEY = "Bearer " + ApiKeyTokens.PREFIX;
    private static final String BATCH_PREVIEW = "/api/v1/batch-jobs/preview";

    private final ApiKeyAuthenticator authenticator;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ThrottledWarn warn;
    private final Counter ok;
    private final Counter forbidden;
    private final Counter rateLimited;
    private final ApiKeyRateLimiter limiter;
    private final ApiAuditQueue audit;

    public ApiKeyAuthFilter(ApiKeyAuthenticator authenticator, ObjectMapper objectMapper, MeterRegistry meters,
                            Clock clock, ApiKeyRateLimiter limiter, ApiAuditQueue audit) {
        this.audit = audit;
        this.limiter = limiter;
        this.authenticator = authenticator;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.warn = new ThrottledWarn(clock);
        this.ok = requests(meters, "ok");
        this.forbidden = requests(meters, "forbidden");
        this.rateLimited = requests(meters, "rate_limited");
    }

    private static Counter requests(MeterRegistry meters, String result) {
        return Counter.builder("conduit.api.requests").description("已认证的 API 密钥请求结果").tag("result", result)
                .register(meters);
    }

    /**
     * 认证密钥并检查开放清单与访问级别（规则见类注释）。认证失败 401 {@code API_KEY_INVALID} 不区分原因；
     * 认证回源出错（数据库不可用等）503 {@code API_KEY_AUTH_UNAVAILABLE}（WARN 每分钟一条）；认证通过后绑定租户起的每一步都在 try 内，
     * 请求结束（含业务异常、审计异常）在 finally 中无条件清理 TenantContext。
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (path == null || !path.startsWith(API_ROOT) || path.startsWith(OTA_DOWNLOAD)
                || header == null || !header.startsWith(BEARER_KEY)) {
            chain.doFilter(request, response);
            return;
        }
        Instant startedAt = clock.instant();
        ApiKeyAuthenticator.Result result;
        try {
            result = authenticator.authenticate(header.substring("Bearer ".length()), request.getRemoteAddr());
        } catch (RuntimeException e) {
            // 认证阶段回源失败（数据库不可用等）：没有可信租户，不审计、不动 TenantContext；日志只记异常类型，绝不记请求头
            if (warn.tryAcquire("auth-unavailable")) {
                log.warn("API key authentication unavailable: error={}", e.getClass().getSimpleName());
            }
            SecurityConfig.writeProblem(response, objectMapper, HttpStatus.SERVICE_UNAVAILABLE,
                    "认证服务暂时不可用，请稍后重试", "API_KEY_AUTH_UNAVAILABLE");
            return;
        }
        if (!(result instanceof ApiKeyAuthenticator.Ok(var principal, var caller, var recentlyUsed))) {
            SecurityConfig.writeProblem(response, objectMapper, HttpStatus.UNAUTHORIZED,
                    "API 密钥无效、已吊销或已过期", "API_KEY_INVALID");
            return;
        }

        boolean escaped = false;
        try {
            // 绑定租户与身份放在 try 内：之后任何一步抛出，finally 都会清理 TenantContext
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal,
                    null, List.of(new SimpleGrantedAuthority("ROLE_" + principal.role()))));
            TenantContext.set(caller.tenantId());
            request.setAttribute(ATTRIBUTE, caller);
            if (!OpenApiCatalog.DOC_PATH.equals(path) && !OpenApiCatalog.allows(path)) {
                forbidden.increment();
                SecurityConfig.writeProblem(response, objectMapper, HttpStatus.FORBIDDEN,
                        "API 密钥不能访问该接口", "API_KEY_PATH_NOT_ALLOWED");
                return;
            }
            if (caller.access() == ApiKeyAccess.READ_ONLY && !PermissionGateFilter.isRead(request)
                    && !("POST".equals(request.getMethod()) && BATCH_PREVIEW.equals(path))) {
                forbidden.increment();
                SecurityConfig.writeProblem(response, objectMapper, HttpStatus.FORBIDDEN,
                        "只读 API 密钥不能执行写操作", "API_KEY_READ_ONLY");
                return;
            }
            ApiKeyRateLimiter.Decision decision = limiter.check(caller);
            if (decision.limit() >= 0) {
                response.setHeader("X-RateLimit-Limit", Integer.toString(decision.limit()));
                response.setHeader("X-RateLimit-Remaining", Integer.toString(decision.remaining()));
            }
            if (!decision.allowed()) {
                rateLimited.increment();
                response.setHeader(HttpHeaders.RETRY_AFTER, "1");
                SecurityConfig.writeProblem(response, objectMapper, HttpStatus.TOO_MANY_REQUESTS,
                        "请求过于频繁", "RATE_LIMITED");
                return;
            }
            // 只有真正放行的请求才记最后使用；认证时读到 60 秒内已记过的直接跳过，不多一条 UPDATE
            if (!recentlyUsed) {
                authenticator.touch(caller.apiKeyId(), request.getRemoteAddr());
            }
            ok.increment();
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException | Error e) {
            escaped = true;
            throw e;
        } finally {
            try {
                record(request, response, caller, path, startedAt, escaped);
            } finally {
                TenantContext.clear();
            }
        }
    }

    /**
     * 提交一条调用记录。审计是旁路：构造或入队抛出的运行时异常只记 WARN（每分钟一条），不改变请求结果、不掩盖业务异常。
     * 异常逃出业务链时 {@code response.getStatus()} 可能仍是 200，按 500 记。
     */
    private void record(HttpServletRequest request, HttpServletResponse response, ApiKeyCaller caller, String path,
                        Instant startedAt, boolean escaped) {
        try {
            int status = escaped ? 500 : response.getStatus();
            int durationMs = (int) Math.min(Integer.MAX_VALUE, Math.max(0, clock.millis() - startedAt.toEpochMilli()));
            if (log.isDebugEnabled()) {
                log.debug("API key call: keyId={} method={} status={} durationMs={}", caller.keyId(),
                        request.getMethod(), status, durationMs);
            }
            audit.offer(new ApiCallRecord(caller.tenantId(), caller.apiKeyId(), request.getMethod(),
                    ApiCallRecord.sanitizePath(path), status, durationMs, request.getRemoteAddr(),
                    Instant.ofEpochMilli(startedAt.toEpochMilli())));
        } catch (RuntimeException e) {
            if (warn.tryAcquire("audit")) {
                log.warn("API key call audit failed: keyId={} error={}", caller.keyId(), e.getClass().getSimpleName());
            }
        }
    }
}
