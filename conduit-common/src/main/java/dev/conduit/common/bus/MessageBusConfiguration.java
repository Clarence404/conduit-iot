package dev.conduit.common.bus;

import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.RedisDownlinkBus;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 消息总线的 Spring 装配：把 Redis Streams 实现注册为 {@link MessageBus} Bean，
 * 供 conduit-transport（发布）与 conduit-server 流水线（消费）共用。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({MessageBusProperties.class, DownlinkBusProperties.class})
public class MessageBusConfiguration {

    /** 总线布局存储（Redis）：server 初始化、切换、封口，transport 读布局、报告已切换。 */
    @Bean
    public BusLayoutStore busLayoutStore(StringRedisTemplate redis) {
        return new RedisBusLayoutStore(redis);
    }

    /** 进程内唯一的布局持有者：批量与单条发布共用；由 transport 的分配器轮次或 server 的布局服务刷新。 */
    @Bean
    public BusLayoutHolder busLayoutHolder(BusLayoutStore store) {
        return new BusLayoutHolder(store);
    }

    /** 基于 Redis Streams 的总线实现；替换总线只需在此改为其他实现。 */
    @Bean
    public MessageBus messageBus(StringRedisTemplate redis, MessageBusProperties props, BusLayoutHolder holder) {
        return new RedisStreamMessageBus(redis, props, holder);
    }

    /** 下行指令总线（server 发布、transport 消费），与上行 {@link MessageBus} 是两个不同类型的 Bean。 */
    @Bean
    public DownlinkBus downlinkBus(StringRedisTemplate redis, DownlinkBusProperties props,
                                   MessageBusProperties busProps) {
        // 复制确认与上行总线共用 conduit.bus.replica-acks / replica-ack-timeout
        return new RedisDownlinkBus(redis, props, busProps.replicaAcks(), busProps.replicaAckTimeout());
    }
}
