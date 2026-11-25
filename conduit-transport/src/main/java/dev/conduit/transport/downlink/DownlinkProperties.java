package dev.conduit.transport.downlink;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * transport 下行消费配置（前缀 conduit.transport.downlink），见 V0.4-A1 spec 6.2～6.3。
 *
 * @param enabled   是否消费下行流；false 时不注册 {@link DownlinkDispatcher}
 * @param group     下行流消费组，所有 transport 实例共用
 * @param batch     每次认领 / 读取的最多条数
 * @param block     读流的最长阻塞时间，也是无已连接身份时的空转间隔；必须小于 Redis 命令超时
 * @param claimIdle 未确认条目空闲多久后可被（任一实例）认领重发，默认 30 秒；须明显大于单次发布等待 PUBACK 的
 *                  {@link DownlinkDispatcher#PUBLISH_TIMEOUT}（10 秒），否则发布还在等待时条目就被别的实例认领重发
 */
@ConfigurationProperties("conduit.transport.downlink")
public record DownlinkProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("conduit-transport-down") String group,
        @DefaultValue("32") int batch,
        @DefaultValue("1s") Duration block,
        @DefaultValue("30s") Duration claimIdle) {
}
