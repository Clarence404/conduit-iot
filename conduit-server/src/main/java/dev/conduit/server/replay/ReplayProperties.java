package dev.conduit.server.replay;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * 遥测重放执行者配置（前缀 conduit.replay，分布式部署 spec 6.5）。
 * 心跳间隔必须明显小于租约：一批内的可恢复错误最长退避约 90 秒，期间只靠心跳续期，续期失败即中止本实例的执行。
 *
 * @param poll      每个实例尝试认领任务的间隔
 * @param lease     认领与每次续期的租约时长；执行者宕机后最多这么久由其他实例接手
 * @param heartbeat 执行期间续期租约的间隔
 */
@ConfigurationProperties("conduit.replay")
public record ReplayProperties(@DefaultValue("2s") Duration poll,
                               @DefaultValue("30s") Duration lease,
                               @DefaultValue("10s") Duration heartbeat) {

    /** 校验三项为正数且心跳短于租约，否则启动失败。 */
    public ReplayProperties {
        if (poll.isNegative() || poll.isZero() || lease.isNegative() || lease.isZero()
                || heartbeat.isNegative() || heartbeat.isZero()) {
            throw new IllegalArgumentException("conduit.replay 的 poll / lease / heartbeat 必须为正数");
        }
        if (heartbeat.compareTo(lease) >= 0) {
            throw new IllegalArgumentException("conduit.replay.heartbeat 必须小于 lease");
        }
    }
}
