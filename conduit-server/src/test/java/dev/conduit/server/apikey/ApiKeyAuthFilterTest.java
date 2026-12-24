package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.web.TestErrorMessages;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * API 密钥认证过滤器：认证阶段异常返回 503 且不放行、不触碰租户上下文；已认证请求提交审计（异常记 500），401 / 503 不审计；
 * 审计入队抛出时仍清理租户上下文且不掩盖业务异常；最后使用时间只在放行且非近期使用时更新。
 */
class ApiKeyAuthFilterTest {

    private static final String TOKEN = "cdk_abcdefghijkl_" + "A".repeat(43);

    private final ApiAuditQueue queue = mock(ApiAuditQueue.class);

    @AfterEach
    void clear() {
        TenantContext.clear();
        SecurityContextHolder.clearContext();
    }

    /** 用与应用相同的 Jackson 配置（含 ProblemDetail 混入，code 写在顶层）。 */
    private MockHttpServletResponse run(RuntimeException thrown, FilterChain chain) throws Exception {
        ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
        when(authenticator.authenticate(anyString(), any())).thenThrow(thrown);
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, TestErrorMessages.problemWriter(), new SimpleMeterRegistry(),
                Clock.systemUTC(), mock(ApiKeyRateLimiter.class), queue);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/devices");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test
    void authenticatorFailureReturns503Problem() throws Exception {
        TenantContext.set(42L);
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse response = run(new DataAccessResourceFailureException("db down"), chain);
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentType()).startsWith("application/problem+json");
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        JsonNode problem = new ObjectMapper().readTree(body);
        assertThat(problem.path("code").asText()).isEqualTo("API_KEY_AUTH_UNAVAILABLE");
        assertThat(problem.path("detail").asText()).isEqualTo("认证服务暂时不可用，请稍后重试");
        assertThat(body).doesNotContain(TOKEN).doesNotContain("db down");
        verifyNoInteractions(chain);
        assertThat(TenantContext.get()).isEqualTo(42L);
    }

    @Test
    void anyRuntimeExceptionAlso503() throws Exception {
        FilterChain chain = mock(FilterChain.class);
        MockHttpServletResponse response = run(new IllegalStateException("boom"), chain);
        assertThat(response.getStatus()).isEqualTo(503);
        verifyNoInteractions(chain);
        assertThat(TenantContext.get()).isNull();
    }

    /** 认证通过、限流放行的过滤器调用。 */
    private MockHttpServletResponse runAuthenticated(FilterChain chain) throws Exception {
        ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
        when(authenticator.authenticate(anyString(), any())).thenReturn(new ApiKeyAuthenticator.Ok(
                new AuthPrincipal(1, 42L, "u", Roles.TENANT_ADMIN),
                new ApiKeyCaller(7, "abcdefghijkl", 42L, ApiKeyAccess.FULL, 5)));
        ApiKeyRateLimiter limiter = mock(ApiKeyRateLimiter.class);
        when(limiter.check(any())).thenReturn(new ApiKeyRateLimiter.Decision(true, 5, 4));
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, TestErrorMessages.problemWriter(),
                new SimpleMeterRegistry(), Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC), limiter, queue);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/devices");
        request.setQueryString("keyword=x");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    private ApiCallRecord queued() {
        ArgumentCaptor<ApiCallRecord> record = ArgumentCaptor.forClass(ApiCallRecord.class);
        verify(queue).offer(record.capture());
        return record.getValue();
    }

    @Test
    void exceptionRecordedAs500() {
        FilterChain chain = (req, res) -> {
            throw new IllegalStateException("boom");
        };
        assertThatThrownBy(() -> runAuthenticated(chain)).isInstanceOf(IllegalStateException.class).hasMessage("boom");
        assertThat(queued().status()).isEqualTo(500);
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void successRecorded() throws Exception {
        runAuthenticated(mock(FilterChain.class));
        assertThat(queued()).isEqualTo(new ApiCallRecord(42L, 7, "GET", "/api/v1/devices", 200, 0, "127.0.0.1",
                Instant.ofEpochMilli(1000)));
    }

    @Test
    void unauthorizedNotQueued() throws Exception {
        ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
        when(authenticator.authenticate(anyString(), any()))
                .thenReturn(new ApiKeyAuthenticator.Failed("bad_secret"));
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, TestErrorMessages.problemWriter(),
                new SimpleMeterRegistry(), Clock.systemUTC(), mock(ApiKeyRateLimiter.class), queue);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/devices");
        request.addHeader("Authorization", "Bearer " + TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, mock(FilterChain.class));
        assertThat(response.getStatus()).isEqualTo(401);
        verifyNoInteractions(queue);
    }

    @Test
    void authUnavailableNotQueued() throws Exception {
        run(new IllegalStateException("boom"), mock(FilterChain.class));
        verifyNoInteractions(queue);
    }

    @Test
    void tenantContextClearedAfterRequest() throws Exception {
        Long[] inside = new Long[1];
        runAuthenticated((req, res) -> inside[0] = TenantContext.get());
        assertThat(inside[0]).isEqualTo(42L);
        assertThat(TenantContext.get()).isNull();
    }

    /** 可定制的已认证调用：返回过滤器用到的 mock 以便核对。 */
    private record Setup(ApiKeyAuthenticator authenticator, MockHttpServletResponse response) {
    }

    private Setup runWith(boolean recentlyUsed, ApiKeyRateLimiter.Decision decision, String method, String path,
                          ApiKeyAccess access, FilterChain chain) throws Exception {
        ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
        when(authenticator.authenticate(anyString(), any())).thenReturn(new ApiKeyAuthenticator.Ok(
                new AuthPrincipal(1, 42L, "u", Roles.TENANT_ADMIN),
                new ApiKeyCaller(7, "abcdefghijkl", 42L, access, 5), recentlyUsed));
        ApiKeyRateLimiter limiter = mock(ApiKeyRateLimiter.class);
        when(limiter.check(any())).thenReturn(decision);
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, TestErrorMessages.problemWriter(),
                new SimpleMeterRegistry(), Clock.systemUTC(), limiter, queue);
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.addHeader("Authorization", "Bearer " + TOKEN);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return new Setup(authenticator, response);
    }

    private static final ApiKeyRateLimiter.Decision ALLOW = new ApiKeyRateLimiter.Decision(true, 5, 4);

    @Test
    void auditFailureStillClearsTenantAndKeepsResponse() throws Exception {
        doThrow(new IllegalStateException("queue broken")).when(queue).offer(any());
        Setup setup = runWith(false, ALLOW, "GET", "/api/v1/devices", ApiKeyAccess.FULL, mock(FilterChain.class));
        assertThat(setup.response().getStatus()).isEqualTo(200);
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void auditFailureDoesNotMaskBusinessException() {
        doThrow(new IllegalStateException("queue broken")).when(queue).offer(any());
        FilterChain chain = (req, res) -> {
            throw new IllegalArgumentException("business");
        };
        assertThatThrownBy(() -> runWith(false, ALLOW, "GET", "/api/v1/devices", ApiKeyAccess.FULL, chain))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("business");
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void touchFailureClearsTenant() {
        FilterChain chain = mock(FilterChain.class);
        assertThatThrownBy(() -> {
            ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
            when(authenticator.authenticate(anyString(), any())).thenReturn(new ApiKeyAuthenticator.Ok(
                    new AuthPrincipal(1, 42L, "u", Roles.TENANT_ADMIN),
                    new ApiKeyCaller(7, "abcdefghijkl", 42L, ApiKeyAccess.FULL, 5)));
            doThrow(new IllegalStateException("touch")).when(authenticator).touch(anyLong(), any());
            ApiKeyRateLimiter limiter = mock(ApiKeyRateLimiter.class);
            when(limiter.check(any())).thenReturn(ALLOW);
            ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, TestErrorMessages.problemWriter(),
                    new SimpleMeterRegistry(), Clock.systemUTC(), limiter, queue);
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/devices");
            request.addHeader("Authorization", "Bearer " + TOKEN);
            filter.doFilter(request, new MockHttpServletResponse(), chain);
        }).isInstanceOf(IllegalStateException.class);
        assertThat(TenantContext.get()).isNull();
        assertThat(queued().status()).isEqualTo(500);
    }

    @Test
    void touchedOnlyWhenAllowedAndNotRecentlyUsed() throws Exception {
        Setup fresh = runWith(false, ALLOW, "GET", "/api/v1/devices", ApiKeyAccess.FULL, mock(FilterChain.class));
        verify(fresh.authenticator()).touch(7, "127.0.0.1");

        Setup recent = runWith(true, ALLOW, "GET", "/api/v1/devices", ApiKeyAccess.FULL, mock(FilterChain.class));
        verify(recent.authenticator(), never()).touch(anyLong(), any());

        Setup limited = runWith(false, new ApiKeyRateLimiter.Decision(false, 5, 0), "GET", "/api/v1/devices",
                ApiKeyAccess.FULL, mock(FilterChain.class));
        assertThat(limited.response().getStatus()).isEqualTo(429);
        verify(limited.authenticator(), never()).touch(anyLong(), any());

        Setup outside = runWith(false, ALLOW, "GET", "/api/v1/users", ApiKeyAccess.FULL, mock(FilterChain.class));
        assertThat(outside.response().getStatus()).isEqualTo(403);
        verify(outside.authenticator(), never()).touch(anyLong(), any());

        Setup readOnly = runWith(false, ALLOW, "DELETE", "/api/v1/devices/x", ApiKeyAccess.READ_ONLY,
                mock(FilterChain.class));
        assertThat(readOnly.response().getStatus()).isEqualTo(403);
        verify(readOnly.authenticator(), never()).touch(anyLong(), any());
    }

    /** 平台密钥按 {@code cdp_} 分派：不碰租户校验器、全程不绑定租户（线程上残留的也清掉）、审计记录没有租户。 */
    @Test
    void platformKeyDispatchedWithoutTenant() throws Exception {
        ApiKeyAuthenticator tenantKeys = mock(ApiKeyAuthenticator.class);
        PlatformApiKeyAuthenticator platformKeys = org.mockito.Mockito.spy(new PlatformApiKeyAuthenticator(
                mock(org.springframework.jdbc.core.JdbcTemplate.class), new SimpleMeterRegistry(), Clock.systemUTC()));
        org.mockito.Mockito.doReturn(new ApiKeyAuthenticator.Ok(new AuthPrincipal(1, null, "root", Roles.PLATFORM_ADMIN),
                new ApiKeyCaller(7, "abcdefghijkl", null, ApiKeyAccess.FULL, 5))).when(platformKeys)
                .authenticate(anyString(), any());
        ApiKeyRateLimiter limiter = mock(ApiKeyRateLimiter.class);
        when(limiter.check(any())).thenReturn(ALLOW);
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(tenantKeys, platformKeys, TestErrorMessages.problemWriter(),
                new SimpleMeterRegistry(), Clock.systemUTC(), limiter, queue);
        TenantContext.set(42L);
        Object[] inside = new Object[2];
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/platform/overview");
        request.addHeader("Authorization", "Bearer cdp_abcdefghijkl_" + "A".repeat(43));
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            inside[0] = TenantContext.get();
            inside[1] = SecurityContextHolder.getContext().getAuthentication().getAuthorities().toString();
        });
        assertThat(inside[0]).isNull();
        assertThat(inside[1]).isEqualTo("[ROLE_PLATFORM_ADMIN]");
        assertThat(TenantContext.get()).isNull();
        assertThat(queued().tenantId()).isNull();
        verifyNoInteractions(tenantKeys);
    }
}
