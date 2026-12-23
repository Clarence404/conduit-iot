package dev.conduit.server.apikey;

import dev.conduit.common.redis.LuaScripts;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/**
 * Redis 固定窗口限流（V0.7-A spec 第 7 节）：一段 Lua 一次往返，对「密钥 + 当前秒」与「租户 + 当前秒」各加一。
 * <p>Redis 出错时放行：限流是保护措施，不应因 Redis 抖动拒绝全部集成；记指标 {@code conduit.api.ratelimit.errors}，
 * WARN 每分钟最多一条。固定窗口在秒边界可能短时达到 2 倍上限。
 */
@Component
public class RedisApiKeyRateLimiter implements ApiKeyRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisApiKeyRateLimiter.class);

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SCRIPT = LuaScripts.load("redis/api-rate-limit.lua", List.class);

    private final StringRedisTemplate redis;
    private final ApiKeyProperties properties;
    private final ThrottledWarn warn;
    private final Counter errors;

    public RedisApiKeyRateLimiter(StringRedisTemplate redis, ApiKeyProperties properties, MeterRegistry meters,
                                  Clock clock) {
        this.redis = redis;
        this.properties = properties;
        this.warn = new ThrottledWarn(clock);
        this.errors = Counter.builder("conduit.api.ratelimit.errors").description("限流时 Redis 出错（已放行）")
                .register(meters);
    }

    @Override
    public Decision check(ApiKeyCaller caller) {
        List<?> counts;
        try {
            counts = redis.execute(SCRIPT, List.of(), "conduit:api:rl:k:" + caller.keyId(),
                    "conduit:api:rl:t:" + caller.tenantId());
        } catch (DataAccessException e) {
            errors.increment();
            if (warn.tryAcquire("redis")) {
                log.warn("API rate limit unavailable, request allowed: error={}", e.getClass().getSimpleName());
            }
            return new Decision(true, -1, 0);
        }
        long keyCount = (Long) counts.get(0);
        long tenantCount = (Long) counts.get(1);
        int limit = caller.rateLimit();
        boolean allowed = keyCount <= limit && tenantCount <= properties.tenantRateLimit();
        return new Decision(allowed, limit, allowed ? (int) (limit - keyCount) : 0);
    }
}
