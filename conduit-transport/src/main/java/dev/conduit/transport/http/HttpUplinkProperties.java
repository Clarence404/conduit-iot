package dev.conduit.transport.http;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * HTTP 上报的配置（前缀 conduit.transport.http，V1.1-A）。
 *
 * @param enabled       是否接收 HTTP 上报
 * @param serverUrl     conduit-server 的地址，用来校验设备密钥
 * @param internalToken 调 server 内部接口的令牌；为空时一律回 503
 * @param maxConcurrent 同时处理的请求数上限，超出回 503，不挤占 MQTT
 * @param maxPerSecond  每台设备每秒的请求数上限，超出回 429
 * @param publishTimeout 等待写入总线的最长时间，超时回 503，设备原样重发
 * @param authFresh     校验通过后多久内不再问 server；重置密钥后旧密钥最多还能用这么久
 * @param authStale     server 不可达时，之前校验通过的结果最多沿用多久
 */
@ConfigurationProperties("conduit.transport.http")
public record HttpUplinkProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("http://localhost:8080") String serverUrl,
        @DefaultValue("") String internalToken,
        @DefaultValue("256") int maxConcurrent,
        @DefaultValue("10") int maxPerSecond,
        @DefaultValue("10s") Duration publishTimeout,
        @DefaultValue("1m") Duration authFresh,
        @DefaultValue("10m") Duration authStale) {

    public HttpUplinkProperties {
        if (maxConcurrent < 1 || maxPerSecond < 1) {
            throw new IllegalArgumentException("conduit.transport.http.max-concurrent and max-per-second must be >= 1");
        }
        if (publishTimeout.toMillis() < 1 || authFresh.isNegative() || authStale.compareTo(authFresh) < 0) {
            throw new IllegalArgumentException("conduit.transport.http: publish-timeout must be positive and "
                    + "auth-stale must not be shorter than auth-fresh");
        }
    }

    /** 不输出令牌。 */
    @Override
    public String toString() {
        return "HttpUplinkProperties[enabled=" + enabled + ", serverUrl=" + serverUrl + ", maxConcurrent="
                + maxConcurrent + ", maxPerSecond=" + maxPerSecond + "]";
    }
}
