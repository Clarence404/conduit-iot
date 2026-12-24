package dev.conduit.server.apikey;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 限流器：脚本结果意外（类型不符、为空、长度不足）同样放行并计 {@code conduit.api.ratelimit.errors}；密钥上限作为第三个参数传入脚本。 */
class RedisApiKeyRateLimiterTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RedisApiKeyRateLimiter limiter = new RedisApiKeyRateLimiter(redis, properties(), meters,
            Clock.systemUTC());
    private final ApiKeyCaller caller = new ApiKeyCaller(1, "abcdefghijkl", 9L, ApiKeyAccess.FULL, 5);

    private static ApiKeyProperties properties() {
        return new ApiKeyProperties(200, 20, 100, new ApiKeyProperties.Audit(10000, Duration.ofDays(30),
                Duration.ofSeconds(1), 500));
    }

    @SuppressWarnings("unchecked")
    private void scriptReturns(Object value) {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenReturn(value);
    }

    private double errors() {
        return meters.counter("conduit.api.ratelimit.errors").count();
    }

    @Test
    void unexpectedTypeFailsOpen() {
        scriptReturns(List.of("x", "y"));
        assertThat(limiter.check(caller)).isEqualTo(new ApiKeyRateLimiter.Decision(true, -1, 0));
        assertThat(errors()).isEqualTo(1);
    }

    @Test
    void nullResultFailsOpen() {
        scriptReturns(null);
        assertThat(limiter.check(caller).limit()).isEqualTo(-1);
        assertThat(errors()).isEqualTo(1);
    }

    @Test
    void shortResultFailsOpen() {
        scriptReturns(List.of(1L));
        assertThat(limiter.check(caller).allowed()).isTrue();
        assertThat(errors()).isEqualTo(1);
    }

    /** 平台密钥：自己的键名，合计上限取 platform-rate-limit（100）而不是租户上限（200）。 */
    @Test
    void platformKeyUsesOwnCountersAndLimit() {
        ApiKeyCaller platform = new ApiKeyCaller(1, "abcdefghijkl", null, ApiKeyAccess.FULL, 5);
        scriptReturns(List.of(2L, 100L));
        assertThat(limiter.check(platform)).isEqualTo(new ApiKeyRateLimiter.Decision(true, 5, 3));
        verify(redis).execute(any(RedisScript.class), eq(List.of()), eq("conduit:api:rl:pk:abcdefghijkl"),
                eq("conduit:api:rl:p"), eq("5"));
        scriptReturns(List.of(2L, 101L));
        assertThat(limiter.check(platform).allowed()).isFalse();
        assertThat(limiter.check(caller).allowed()).isTrue();
        verify(redis).execute(any(RedisScript.class), eq(List.of()), eq("conduit:api:rl:k:abcdefghijkl"),
                eq("conduit:api:rl:t:9"), eq("5"));
    }

    @Test
    void normalResult() {
        scriptReturns(List.of(2L, 3L));
        assertThat(limiter.check(caller)).isEqualTo(new ApiKeyRateLimiter.Decision(true, 5, 3));
        scriptReturns(List.of(6L, 3L));
        assertThat(limiter.check(caller)).isEqualTo(new ApiKeyRateLimiter.Decision(false, 5, 0));
        scriptReturns(List.of(1L, 201L));
        assertThat(limiter.check(caller).allowed()).isFalse();
        assertThat(errors()).isZero();
    }
}
