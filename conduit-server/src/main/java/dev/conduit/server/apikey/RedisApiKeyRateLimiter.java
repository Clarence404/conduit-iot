package dev.conduit.server.apikey;

import dev.conduit.common.redis.LuaScripts;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/**
 * Redis 固定窗口限流（V0.7-A spec 第 7 节）：一段 Lua 一次往返，「密钥 + 当前秒」总是加一，「租户 + 当前秒」只在密钥本秒
 * 未超出自己的上限时才加一（一把密钥狂刷不会耗尽同租户其他密钥的额度）。
 * <p>平台密钥用自己的一组键：每把 {@code conduit:api:rl:pk:{keyId}}，全部平台密钥合计 {@code conduit:api:rl:p}，与任何租户互不影响。
 * <p>限流出错时放行：限流是保护措施，不应因 Redis 抖动拒绝全部集成。不只 Redis 访问异常，脚本返回意外结果（类型或长度不符）
 * 等任何运行时异常同样放行；记指标 {@code conduit.api.ratelimit.errors}，WARN 每分钟最多一条。固定窗口在秒边界可能短时达到 2 倍上限。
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
        int limit = caller.rateLimit();
        long keyCount;
        long tenantCount;
        try {
            List<?> counts = redis.execute(SCRIPT, List.of(),
                    (caller.platform() ? "conduit:api:rl:pk:" : "conduit:api:rl:k:") + caller.keyId(),
                    caller.platform() ? "conduit:api:rl:p" : "conduit:api:rl:t:" + caller.tenantId(),
                    Integer.toString(limit));
            keyCount = ((Number) counts.get(0)).longValue();
            tenantCount = ((Number) counts.get(1)).longValue();
        } catch (RuntimeException e) {
            // Redis 不可用、脚本结果为空 / 类型不符等一律放行；日志只记异常类型
            errors.increment();
            if (warn.tryAcquire("redis")) {
                log.warn("API rate limit unavailable, request allowed: error={}", e.getClass().getSimpleName());
            }
            return new Decision(true, -1, 0);
        }
        boolean allowed = keyCount <= limit && tenantCount
                <= (caller.platform() ? properties.platformRateLimit() : properties.tenantRateLimit());
        return new Decision(allowed, limit, allowed ? (int) (limit - keyCount) : 0);
    }
}
