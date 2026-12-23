package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.auth.Roles;
import dev.conduit.server.tenant.TenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** API 密钥认证过滤器：认证阶段异常返回 503 且不放行、不触碰租户上下文；已认证请求提交审计（异常记 500），401 / 503 不审计。 */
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
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, Jackson2ObjectMapperBuilder.json().build(), new SimpleMeterRegistry(),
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
        assertThat(response.getContentType()).isEqualTo("application/problem+json");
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
                new ApiKeyCaller(7, "abcdefghijkl", 42, ApiKeyAccess.FULL, 5)));
        ApiKeyRateLimiter limiter = mock(ApiKeyRateLimiter.class);
        when(limiter.check(any())).thenReturn(new ApiKeyRateLimiter.Decision(true, 5, 4));
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, Jackson2ObjectMapperBuilder.json().build(),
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
        assertThat(queued()).isEqualTo(new ApiCallRecord(42, 7, "GET", "/api/v1/devices", 200, 0, "127.0.0.1",
                Instant.ofEpochMilli(1000)));
    }

    @Test
    void unauthorizedNotQueued() throws Exception {
        ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
        when(authenticator.authenticate(anyString(), any()))
                .thenReturn(new ApiKeyAuthenticator.Failed("bad_secret"));
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, Jackson2ObjectMapperBuilder.json().build(),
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
}
