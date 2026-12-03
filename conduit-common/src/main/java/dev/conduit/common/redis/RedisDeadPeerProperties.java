package dev.conduit.common.redis;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Redis 死连接检测配置（前缀 {@code conduit.redis}）。
 *
 * <p>{@code dead-peer-timeout}：对端整机失联（断电、网络黑洞，内核不回 RST）时，多久判定连接已死并断开重连。
 * 未设置或不大于 0 时完全不启用，Lettuce 的客户端选项与 Netty 管道保持原样（独立部署、拆分部署、本地开发的现状）。
 * 设置后：已发出请求却超过该时长没有收到任何响应字节即断开连接；空闲连接开启 TCP keepalive，探测总时长不超过该值。
 * 断开后由 Lettuce 自动重连，哨兵模式下重连会重新向哨兵查询当前主库。
 * 必须明显大于最长的阻塞命令等待时间（流水线与下行分发的 XREADGROUP BLOCK 均为 1 秒），否则正常的阻塞读会被误判。
 *
 * @param deadPeerTimeout 判定死连接的时长；null 或不大于 0 表示不启用
 */
@ConfigurationProperties(prefix = "conduit.redis")
public record RedisDeadPeerProperties(Duration deadPeerTimeout) {

    /** 是否启用死连接检测。 */
    public boolean enabled() {
        return deadPeerTimeout != null && deadPeerTimeout.compareTo(Duration.ZERO) > 0;
    }
}
