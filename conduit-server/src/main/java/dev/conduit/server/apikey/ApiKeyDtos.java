package dev.conduit.server.apikey;

import java.time.Instant;
import java.util.List;

/**
 * API 密钥管理接口的请求与视图（V0.7-A spec 9.1、9.2）。视图在「我的密钥」与「本租户密钥」两处同形，从不含 secret 或哈希；
 * 完整密钥文本只在 {@link CreatedView#token()} 中出现一次。
 */
public final class ApiKeyDtos {

    private ApiKeyDtos() {
    }

    /**
     * 创建请求（严格读取，未知字段 400 {@code UNKNOWN_FIELD}）。
     *
     * @param name          名称，1～64 码点、不含控制字符，本人未吊销的密钥中唯一
     * @param access        {@code FULL} / {@code READ_ONLY}，必填
     * @param rateLimit     每秒请求数，缺省 {@code min(default-rate-limit, maxRateLimit)}
     * @param expiresInDays 30 / 90 / 365 / 730；省略为 365，显式 null 为不过期
     */
    public record CreateRequest(String name, String access, Integer rateLimit, Integer expiresInDays) {
    }

    /** 所属用户。 */
    public record UserRef(String username, String displayName) {
    }

    /**
     * 密钥视图。
     *
     * @param expired {@code expiresAt} 非空且不晚于当前时刻（状态列仍为 ACTIVE）
     * @param user    所属用户；用户已不存在时为 null
     */
    public record KeyView(long id, String keyId, String name, String access, int rateLimit, String status,
                          Instant expiresAt, boolean expired, Instant createdAt, String createdByName,
                          Instant lastUsedAt, String lastUsedIp, Instant revokedAt, String revokedByName,
                          UserRef user) {
    }

    /** 创建响应：视图与只出现这一次的完整密钥文本。 */
    public record CreatedView(KeyView key, String token) {
        /** 不在 toString 中输出 token。 */
        @Override
        public String toString() {
            return "CreatedView[key=" + key + "]";
        }
    }

    /**
     * 密钥分页。
     *
     * @param maxRateLimit 单把密钥可设的每秒请求数上限（供界面校验）
     */
    public record KeyPage(List<KeyView> items, long total, long page, long size, int maxRateLimit) {
    }
}
