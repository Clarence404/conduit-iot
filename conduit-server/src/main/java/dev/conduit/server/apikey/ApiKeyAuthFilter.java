package dev.conduit.server.apikey;

import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.ProblemWriter;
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
 * 以 {@code Bearer cdk_}（或平台密钥 {@code Bearer cdp_}）开头的请求；完全跳过固件下载 {@code /api/v1/ota/download/**}（设备升级令牌也是 Bearer + base64url，
 * 可能恰好以 {@code cdk_} 开头）。其他路径不处理，{@code JwtAuthFilter} 也跳过 {@code cdk_} 值，请求按未认证处理。
 * <p>认证通过后以密钥所属用户的身份（权限 {@code ROLE_<角色>}、绑定租户）继续，之后的改密码闸门、shadow 下的路径矩阵、
 * enforce 下的权限网关与 SQL 范围过滤全部照常执行：密钥的权限 = 用户当前权限 ∩ 访问级别 ∩ 开放清单。本过滤器在调用业务之前
 * 依次检查开放清单（403 {@code API_KEY_PATH_NOT_ALLOWED}，文档地址单独放行）与访问级别（只读密钥对写请求 403
 * {@code API_KEY_READ_ONLY}，读写判定同 {@code PermissionGateFilter.isRead}，另允许 {@code POST /api/v1/batch-jobs/preview}）。
 * 两项都通过后才限流（{@link ApiKeyRateLimiter}，403 不消耗额度）：超限 429 {@code RATE_LIMITED} + {@code Retry-After: 1}；
 * 限流头 {@code X-RateLimit-Limit} / {@code X-RateLimit-Remaining} 在调用业务前写入，限流不可用时放行且不带头。
 * <p>认证通过的每个请求（含清单外 / 只读的 403、429 与异常，异常记 500）结束时向 {@link ApiAuditQueue} 提交一条调用记录；
 * 认证失败的 401 与认证不可用的 503 没有可信身份，不审计。
 * <p>平台密钥（{@code cdp_}，{@link PlatformApiKeyAuthenticator}）走同一流程：范围按 {@link PlatformApiCatalog} 的方法 + 路径，
 * 身份为创建它的平台管理员、不绑定租户，通过本过滤器的写请求在结束时另记一行带状态码的 INFO。两类密钥互不通用，差异都在 {@link ApiKeyScheme}。
 * <p>不注册为 Spring Bean（避免 Servlet 容器再注册一次、执行两遍），由 {@code SecurityConfig} 构造并挂进 Security 过滤链。
 */
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    /** 请求属性名：已认证的 {@link ApiKeyCaller}。 */
    public static final String ATTRIBUTE = ApiKeyCaller.class.getName();

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthFilter.class);
    private static final String API_ROOT = "/api/v1/";
    private static final String OTA_DOWNLOAD = "/api/v1/ota/download/";

    private final List<ApiKeyScheme> schemes;
    private final MeterRegistry meters;
    private final ProblemWriter problems;
    private final Clock clock;
    private final ThrottledWarn warn;
    private final ApiKeyRateLimiter limiter;
    private final ApiAuditQueue audit;

    /** 只认租户密钥。 */
    ApiKeyAuthFilter(ApiKeyAuthenticator authenticator, ProblemWriter problems, MeterRegistry meters,
                     Clock clock, ApiKeyRateLimiter limiter, ApiAuditQueue audit) {
        this(List.of(new TenantApiKeyScheme(authenticator)), problems, meters, clock, limiter, audit);
    }

    /** 同时认租户密钥与平台密钥。 */
    public ApiKeyAuthFilter(ApiKeyAuthenticator authenticator, PlatformApiKeyAuthenticator platform,
                            ProblemWriter problems, MeterRegistry meters, Clock clock, ApiKeyRateLimiter limiter,
                            ApiAuditQueue audit) {
        this(List.of(new TenantApiKeyScheme(authenticator), platform), problems, meters, clock, limiter, audit);
    }

    private ApiKeyAuthFilter(List<ApiKeyScheme> schemes, ProblemWriter problems, MeterRegistry meters, Clock clock,
                             ApiKeyRateLimiter limiter, ApiAuditQueue audit) {
        this.audit = audit;
        this.limiter = limiter;
        this.schemes = schemes;
        this.meters = meters;
        this.problems = problems;
        this.clock = clock;
        this.warn = new ThrottledWarn(clock);
        // 启动时即注册全部序列
        for (ApiKeyScheme scheme : schemes) {
            List.of("ok", "forbidden", "rate_limited").forEach(result -> requests(scheme, result));
        }
    }

    /** 该类密钥某种结果的计数器（已注册时返回同一个）。 */
    private Counter requests(ApiKeyScheme scheme, String result) {
        return Counter.builder(scheme.requestsMetric()).description("已认证的 API 密钥请求结果").tag("result", result)
                .register(meters);
    }

    /** 按 Authorization 头的前缀选密钥类别；不是 API 密钥时为 null。 */
    private ApiKeyScheme schemeOf(String header) {
        for (ApiKeyScheme scheme : schemes) {
            if (header != null && header.startsWith("Bearer " + scheme.prefix())) {
                return scheme;
            }
        }
        return null;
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
                || schemeOf(header) == null) {
            chain.doFilter(request, response);
            return;
        }
        ApiKeyScheme scheme = schemeOf(header);
        Instant startedAt = clock.instant();
        ApiKeyAuthenticator.Result result;
        try {
            result = scheme.authenticate(header.substring("Bearer ".length()), request.getRemoteAddr());
        } catch (RuntimeException e) {
            // 认证阶段回源失败（数据库不可用等）：没有可信租户，不审计、不动 TenantContext；日志只记异常类型，绝不记请求头
            if (warn.tryAcquire("auth-unavailable")) {
                log.warn("API key authentication unavailable: error={}", e.getClass().getSimpleName());
            }
            problems.write(request, response, HttpStatus.SERVICE_UNAVAILABLE, "API_KEY_AUTH_UNAVAILABLE");
            return;
        }
        if (!(result instanceof ApiKeyAuthenticator.Ok(var principal, var caller, var recentlyUsed))) {
            problems.write(request, response, HttpStatus.UNAUTHORIZED, "API_KEY_INVALID");
            return;
        }

        boolean escaped = false;
        boolean forwarded = false;
        try {
            // 绑定租户与身份放在 try 内：之后任何一步抛出，finally 都会清理 TenantContext
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal,
                    null, List.of(new SimpleGrantedAuthority("ROLE_" + principal.role()))));
            if (caller.platform()) {
                // 平台密钥不绑定租户；清掉线程上可能残留的值，平台接口与 JWT 平台管理员的状态一致
                TenantContext.clear();
            } else {
                TenantContext.set(caller.tenantId());
            }
            request.setAttribute(ATTRIBUTE, caller);
            if (!scheme.allows(request)) {
                requests(scheme, "forbidden").increment();
                problems.write(request, response, HttpStatus.FORBIDDEN, "API_KEY_PATH_NOT_ALLOWED");
                return;
            }
            if (caller.access() == ApiKeyAccess.READ_ONLY && !scheme.readOnlyAllows(request)) {
                requests(scheme, "forbidden").increment();
                problems.write(request, response, HttpStatus.FORBIDDEN, "API_KEY_READ_ONLY");
                return;
            }
            ApiKeyRateLimiter.Decision decision = limiter.check(caller);
            if (decision.limit() >= 0) {
                response.setHeader("X-RateLimit-Limit", Integer.toString(decision.limit()));
                response.setHeader("X-RateLimit-Remaining", Integer.toString(decision.remaining()));
            }
            if (!decision.allowed()) {
                requests(scheme, "rate_limited").increment();
                response.setHeader(HttpHeaders.RETRY_AFTER, "1");
                problems.write(request, response, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED");
                return;
            }
            // 只有真正放行的请求才记最后使用；认证时读到 60 秒内已记过的直接跳过，不多一条 UPDATE
            if (!recentlyUsed) {
                scheme.touch(caller.apiKeyId(), request.getRemoteAddr());
            }
            requests(scheme, "ok").increment();
            forwarded = true;
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException | Error e) {
            escaped = true;
            throw e;
        } finally {
            try {
                if (forwarded && caller.platform() && !scheme.readOnlyAllows(request)) {
                    // 审计是尽力而为；平台写操作影响全部租户，另记一行 INFO（不含查询串与请求体）。
                    // 结束时才记并带状态码：之后的过滤器仍可能拒绝（如创建人须先改密码 403）
                    log.info("Platform API key write: keyId={} method={} path={} status={} operator={}",
                            caller.keyId(), request.getMethod(), ApiCallRecord.sanitizePath(path),
                            escaped ? 500 : response.getStatus(), principal.username());
                }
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
