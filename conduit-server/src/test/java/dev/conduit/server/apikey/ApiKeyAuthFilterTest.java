package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.tenant.TenantContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.nio.charset.StandardCharsets;
import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** API 密钥认证过滤器：认证阶段数据库等异常返回 503 problem+json，不放行、不触碰租户上下文。 */
class ApiKeyAuthFilterTest {

    private static final String TOKEN = "cdk_abcdefghijkl_" + "A".repeat(43);

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    /** 用与应用相同的 Jackson 配置（含 ProblemDetail 混入，code 写在顶层）。 */
    private MockHttpServletResponse run(RuntimeException thrown, FilterChain chain) throws Exception {
        ApiKeyAuthenticator authenticator = mock(ApiKeyAuthenticator.class);
        when(authenticator.authenticate(anyString(), any())).thenThrow(thrown);
        ApiKeyAuthFilter filter = new ApiKeyAuthFilter(authenticator, Jackson2ObjectMapperBuilder.json().build(), new SimpleMeterRegistry(),
                Clock.systemUTC(), mock(ApiKeyRateLimiter.class));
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
}
