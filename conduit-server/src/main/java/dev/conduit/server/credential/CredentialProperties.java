package dev.conduit.server.credential;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 在线轮换密钥配置（前缀 conduit.credential，V0.4-B spec 4.5）。任一项非正时启动失败。
 *
 * @param rotationTtl   轮换有效期：发起后这么久内设备没用新密钥连上即过期（批量发起时再取任务跟踪截止的较小值）
 * @param ackTimeout    确认超时：PENDING 这么久没有收到设备确认即过期（NO_ACK）
 * @param sweepInterval 过期清扫间隔
 * @param sweepBatch    每轮清扫最多处理的到期轮换数
 * @param retention     终态记录保留时长（按创建时间每天清理）
 */
@ConfigurationProperties("conduit.credential")
public record CredentialProperties(@DefaultValue("24h") Duration rotationTtl,
                                   @DefaultValue("2m") Duration ackTimeout,
                                   @DefaultValue("10s") Duration sweepInterval,
                                   @DefaultValue("500") int sweepBatch,
                                   @DefaultValue("90d") Duration retention) {

    /** 五项必须为正数，否则启动失败。 */
    public CredentialProperties {
        if (!positive(rotationTtl) || !positive(ackTimeout) || !positive(sweepInterval) || sweepBatch <= 0
                || !positive(retention)) {
            throw new IllegalArgumentException("conduit.credential 的 rotation-ttl / ack-timeout / sweep-interval / "
                    + "sweep-batch / retention 必须为正数");
        }
    }

    /** 缺省配置（与 application.yml 一致），供不经 Spring 装配的测试使用。 */
    public static CredentialProperties defaults() {
        return new CredentialProperties(Duration.ofHours(24), Duration.ofMinutes(2), Duration.ofSeconds(10), 500,
                Duration.ofDays(90));
    }

    private static boolean positive(Duration d) {
        return d != null && !d.isNegative() && !d.isZero();
    }
}
