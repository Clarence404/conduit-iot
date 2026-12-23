package dev.conduit.server.apikey;

import dev.conduit.server.auth.Roles;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * API 密钥按秒限流（V0.7-A spec 第 7 节）：响应头、超限 429、被拒也计数、清单外 / 只读拒绝不计数、Redis 出错放行、
 * 请求指标与限流键过期。租户合计上限见 {@link ApiTenantRateLimitIT}。
 */
class ApiRateLimitIT extends ApiRateLimitTestSupport {

    @Autowired
    MeterRegistry meters;

    @MockitoSpyBean
    StringRedisTemplate template;

    private String jwt;

    @BeforeEach
    void setUp() throws Exception {
        long tenant = createTenant("akr-");
        jwt = bearer(login(createUser(tenant, Roles.TENANT_ADMIN, false), TEST_PASSWORD));
    }

    private double requests(String result) {
        return meters.get("conduit.api.requests").tag("result", result).counter().count();
    }

    private long count(Key key, long second) {
        String v = redis.opsForValue().get("conduit:api:rl:k:" + key.keyId() + ":" + second);
        return v == null ? 0 : Long.parseLong(v);
    }

    @Test
    void headersOnSuccess() throws Exception {
        MockHttpServletResponse res = devices(createKey(jwt, "FULL", 5));
        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getHeader("X-RateLimit-Limit")).isEqualTo("5");
        assertThat(res.getHeader("X-RateLimit-Remaining")).isEqualTo("4");
        assertThat(res.getHeader("Retry-After")).isNull();
    }

    @Test
    void exceedKeyLimit() throws Exception {
        Key key = createKey(jwt, "FULL", 5);
        List<MockHttpServletResponse> responses = burst(8, key).responses();
        assertThat(responses).extracting(MockHttpServletResponse::getStatus)
                .containsExactly(200, 200, 200, 200, 200, 429, 429, 429);
        assertThat(responses).extracting(r -> r.getHeader("X-RateLimit-Remaining"))
                .containsExactly("4", "3", "2", "1", "0", "0", "0", "0");
        MockHttpServletResponse rejected = responses.get(5);
        assertThat(rejected.getHeader("Retry-After")).isEqualTo("1");
        assertThat(rejected.getHeader("X-RateLimit-Limit")).isEqualTo("5");
        assertThat(rejected.getContentType()).startsWith("application/problem+json");
        var problem = json.readTree(rejected.getContentAsString(StandardCharsets.UTF_8));
        assertThat(problem.path("code").asText()).isEqualTo("RATE_LIMITED");
        assertThat(problem.path("detail").asText()).isEqualTo("请求过于频繁");
    }

    @Test
    void rejectedAlsoCounted() throws Exception {
        Key key = createKey(jwt, "FULL", 1);
        Burst b = burst(4, key);
        assertThat(b.responses()).extracting(MockHttpServletResponse::getStatus).containsExactly(200, 429, 429, 429);
        assertThat(count(key, b.second())).isEqualTo(4);
    }

    @Test
    void forbiddenNotCounted() throws Exception {
        Key key = createKey(jwt, "READ_ONLY", 5);
        double before = requests("forbidden");
        String header = "Bearer " + key.token();
        assertThat(mvc.perform(get("/api/v1/users").header(HttpHeaders.AUTHORIZATION, header))
                .andReturn().getResponse().getStatus()).isEqualTo(403);
        MockHttpServletResponse write = mvc.perform(post("/api/v1/products").header(HttpHeaders.AUTHORIZATION, header)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}")).andReturn().getResponse();
        assertThat(write.getStatus()).isEqualTo(403);
        assertThat(write.getHeader("X-RateLimit-Limit")).isNull();
        assertThat(requests("forbidden") - before).isEqualTo(2);
        assertThat(redis.keys("conduit:api:rl:k:" + key.keyId() + ":*")).isEmpty();
    }

    @Test
    void redisDownFailsOpen() throws Exception {
        Key key = createKey(jwt, "FULL", 1);
        doThrow(new RedisConnectionFailureException("down")).when(template).execute(
                argThat((RedisScript<List<?>> s) -> s != null && s.getScriptAsString().contains("INCR")),
                anyList(), any(Object[].class));
        double errors = meters.get("conduit.api.ratelimit.errors").counter().count();
        double ok = requests("ok");
        for (int i = 0; i < 2; i++) {
            MockHttpServletResponse res = devices(key);
            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getHeader("X-RateLimit-Limit")).isNull();
            assertThat(res.getHeader("X-RateLimit-Remaining")).isNull();
        }
        assertThat(meters.get("conduit.api.ratelimit.errors").counter().count() - errors).isEqualTo(2);
        assertThat(requests("ok") - ok).isEqualTo(2);
    }

    @Test
    void requestsMetric() throws Exception {
        Key key = createKey(jwt, "FULL", 2);
        // 指标是累计值：连发跨秒时整批重来，并重新取基线
        double ok;
        double limited;
        Burst b;
        do {
            ok = requests("ok");
            limited = requests("rate_limited");
            long start = redisMillis();
            while (start % 1000 >= 100) {
                Thread.sleep(10);
                start = redisMillis();
            }
            b = new Burst(start / 1000, List.of(devices(key), devices(key), devices(key), devices(key), devices(key)));
        } while (redisMillis() / 1000 != b.second());
        assertThat(b.responses().stream().filter(r -> r.getStatus() == 200).count()).isEqualTo(2);
        assertThat(requests("ok") - ok).isEqualTo(2);
        assertThat(requests("rate_limited") - limited).isEqualTo(3);
    }

    @Test
    void keysExpire() throws Exception {
        Key key = createKey(jwt, "FULL", 5);
        Burst b = burst(1, key);
        long tenantId = jdbc.queryForObject("select tenant_id from api_key where id = ?", Long.class, key.id());
        for (String name : List.of("conduit:api:rl:k:" + key.keyId() + ":" + b.second(),
                "conduit:api:rl:t:" + tenantId + ":" + b.second())) {
            assertThat(redis.getExpire(name, TimeUnit.MILLISECONDS)).as(name).isBetween(1L, 2000L);
        }
    }
}
