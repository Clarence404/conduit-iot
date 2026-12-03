package dev.conduit.common.redis;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.resource.NettyCustomizer;
import io.netty.channel.Channel;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientOptionsBuilderCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Redis 死连接检测的 Spring 装配（{@code conduit.redis.dead-peer-timeout}，server 与 transport 共用）。
 *
 * <p>两部分，都只在配置了正的 dead-peer-timeout 时生效，否则是空操作，Lettuce 的行为与不引入本配置时完全相同：
 * <ul>
 *   <li>Netty 管道最前端加 {@link DeadPeerHandler}：已发出请求却超时未收到任何字节即断开，由 Lettuce 重连（哨兵模式下重新查主库）。
 *       这覆盖「请求在途时对端断电」：此时 TCP keepalive 不工作（连接并不空闲），而 TCP_USER_TIMEOUT 需要 Netty epoll 原生传输，
 *       引入它会改变所有部署的默认传输，所以在应用层实现。</li>
 *   <li>TCP keepalive（空闲 timeout/2 后开始探测，间隔约 timeout/6，3 次）：空闲连接也能在 timeout 内发现对端失联。
 *       扩展参数经 JDK 的 {@code jdk.net.ExtendedSocketOptions} 设置（Linux / macOS 支持）；平台不支持时 Lettuce 只记一条告警，
 *       退化为系统默认的 keepalive，不影响启动。</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RedisDeadPeerProperties.class)
public class RedisDeadPeerConfiguration {

    /** Netty 处理器在管道中的名称。 */
    static final String HANDLER_NAME = "conduitDeadPeer";

    /** 给 Lettuce 的 ClientResources 装上 Netty 定制器：每条新连接加一个死对端检测处理器。 */
    @Bean
    public ClientResourcesBuilderCustomizer conduitDeadPeerClientResourcesCustomizer(RedisDeadPeerProperties props) {
        return builder -> {
            if (props.enabled()) {
                builder.nettyCustomizer(nettyCustomizer(props.deadPeerTimeout()));
            }
        };
    }

    /** 在 Spring Boot 已设好的套接字选项（连接超时等）之上开启 TCP keepalive。 */
    @Bean
    public LettuceClientOptionsBuilderCustomizer conduitDeadPeerSocketOptionsCustomizer(RedisDeadPeerProperties props) {
        return builder -> applySocketOptions(builder, props);
    }

    /**
     * 按配置修改 ClientOptions 的套接字选项；未启用时不做任何改动。
     *
     * @param builder Spring Boot 正在构建的客户端选项
     * @param props   死连接检测配置
     */
    static void applySocketOptions(ClientOptions.Builder builder, RedisDeadPeerProperties props) {
        if (!props.enabled()) {
            return;
        }
        SocketOptions current = builder.build().getSocketOptions();
        builder.socketOptions(current.mutate().keepAlive(keepAlive(props.deadPeerTimeout())).build());
    }

    /**
     * keepalive 参数：空闲 timeout/2 后探测，间隔 timeout/6，3 次（各至少 1 秒，JDK 选项精度为秒），总时长约为 timeout。
     */
    static SocketOptions.KeepAliveOptions keepAlive(Duration timeout) {
        long seconds = Math.max(1, timeout.toSeconds());
        return SocketOptions.KeepAliveOptions.builder()
                .enable()
                .idle(Duration.ofSeconds(Math.max(1, seconds / 2)))
                .interval(Duration.ofSeconds(Math.max(1, seconds / 6)))
                .count(3)
                .build();
    }

    /** 构造给每条连接加死对端检测处理器的 Netty 定制器。 */
    static NettyCustomizer nettyCustomizer(Duration timeout) {
        long nanos = timeout.toNanos();
        return new NettyCustomizer() {
            @Override
            public void afterChannelInitialized(Channel channel) {
                channel.pipeline().addFirst(HANDLER_NAME, new DeadPeerHandler(nanos, System::nanoTime));
            }
        };
    }
}
