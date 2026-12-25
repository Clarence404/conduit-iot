package dev.conduit.server.forward;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

/**
 * 数据转发配置（前缀 conduit.forward，V0.7-B 第二批）。取值非正时启动失败。除 {@code maxBacklog} 外只供测试调小。
 * 允许的内网网段与事件推送共用 {@code conduit.push.allowed-networks}。
 *
 * @param maxBacklog        每个转发最多占用的空间（压缩后，待发与失败合计）
 * @param poll              查找待发批次的间隔
 * @param sentRetention     送达记录保留时长
 * @param failedRetention   失败、放弃记录与每小时统计的保留时长
 * @param dispatcherEnabled 本实例是否发送（测试关闭后手动驱动）
 */
@ConfigurationProperties("conduit.forward")
public record ForwardProperties(@DefaultValue("1GB") DataSize maxBacklog,
                                @DefaultValue("2s") Duration poll,
                                @DefaultValue("3d") Duration sentRetention,
                                @DefaultValue("30d") Duration failedRetention,
                                @DefaultValue("true") boolean dispatcherEnabled) {

    public ForwardProperties {
        for (Duration d : new Duration[]{poll, sentRetention, failedRetention}) {
            if (d == null || d.isNegative() || d.isZero()) {
                throw new IllegalArgumentException("conduit.forward 的时长必须为正数");
            }
        }
        if (maxBacklog == null || maxBacklog.toBytes() <= 0) {
            throw new IllegalArgumentException("conduit.forward.max-backlog 必须为正数");
        }
    }
}
