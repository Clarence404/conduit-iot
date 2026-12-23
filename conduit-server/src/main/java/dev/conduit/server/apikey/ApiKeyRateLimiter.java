package dev.conduit.server.apikey;

/**
 * API 密钥限流（V0.7-A spec 第 7 节）：按密钥与按租户两个每秒上限，任一超出即拒绝。
 */
public interface ApiKeyRateLimiter {

    /**
     * 一次限流判定。
     *
     * @param allowed   是否放行
     * @param limit     密钥的每秒上限；-1 表示限流不可用（放行且不写限流响应头）
     * @param remaining 密钥本秒剩余次数（不小于 0，被拒时为 0）
     */
    record Decision(boolean allowed, int limit, int remaining) {
    }

    /**
     * 为该调用方计一次请求并判定是否放行；被拒的请求同样计数。限流存储出错时放行，不抛异常。
     */
    Decision check(ApiKeyCaller caller);
}
