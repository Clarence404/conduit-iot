package dev.conduit.server.apikey;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 开放 API 配置（前缀 conduit.api，V0.7-A）。任一项非正时启动失败。
 *
 * @param tenantRateLimit  同一租户全部密钥合计每秒请求数上限
 * @param defaultRateLimit 创建密钥时缺省的每秒请求数
 * @param platformRateLimit 全部平台密钥合计每秒请求数上限
 * @param audit            调用审计（{@code conduit.api.audit.*}）
 */
@ConfigurationProperties("conduit.api")
public record ApiKeyProperties(@DefaultValue("200") int tenantRateLimit,
                               @DefaultValue("20") int defaultRateLimit,
                               @DefaultValue("100") int platformRateLimit,
                               @DefaultValue Audit audit) {

    /**
     * 调用审计参数。
     *
     * @param queueCapacity 内存队列容量，满了丢弃新记录
     * @param retention     调用记录保留期
     * @param flushInterval 批量写入间隔
     * @param batchSize     攒满即写的条数
     */
    public record Audit(@DefaultValue("10000") int queueCapacity,
                        @DefaultValue("30d") Duration retention,
                        @DefaultValue("1s") Duration flushInterval,
                        @DefaultValue("500") int batchSize) {

        /** 任一项非正则启动失败。 */
        public Audit {
            if (queueCapacity <= 0 || batchSize <= 0 || !positive(retention) || !positive(flushInterval)) {
                throw new IllegalArgumentException("conduit.api.audit 的各项必须为正数");
            }
        }

        private static boolean positive(Duration d) {
            return d != null && !d.isZero() && !d.isNegative();
        }
    }

    /** 限流值非正则启动失败。 */
    public ApiKeyProperties {
        if (tenantRateLimit <= 0 || defaultRateLimit <= 0 || platformRateLimit <= 0) {
            throw new IllegalArgumentException("conduit.api 的 tenant-rate-limit / default-rate-limit / platform-rate-limit 必须为正数");
        }
    }

    /** 单把密钥可设的每秒请求数上限：不超过 1000，也不超过租户上限。 */
    public int maxRateLimit() {
        return Math.min(1000, tenantRateLimit);
    }
}
