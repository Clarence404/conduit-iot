package dev.conduit.common.redis;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RedisDeadPeerConfiguration} 单元测试：缺省（未设置或 0）时客户端选项与 Netty 管道原样不动；
 * 设置后开启 keepalive、保留 Spring Boot 已设的连接超时，并在每条连接上加死对端处理器。
 */
class RedisDeadPeerConfigurationTest {

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
            .withUserConfiguration(RedisDeadPeerConfiguration.class)
            .withPropertyValues("spring.data.redis.connect-timeout=3s");

    @Test
    void defaultLeavesSocketOptionsUntouched() {
        SocketOptions original = SocketOptions.builder().connectTimeout(Duration.ofSeconds(3)).build();
        for (Duration d : new Duration[]{null, Duration.ZERO, Duration.ofSeconds(-1)}) {
            ClientOptions.Builder b = ClientOptions.builder().socketOptions(original);
            RedisDeadPeerConfiguration.applySocketOptions(b, new RedisDeadPeerProperties(d));
            assertThat(b.build().getSocketOptions()).isSameAs(original);
        }
    }

    @Test
    void enabledTurnsOnKeepAliveAndKeepsConnectTimeout() {
        ClientOptions.Builder b = ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofSeconds(3)).build());
        RedisDeadPeerConfiguration.applySocketOptions(b, new RedisDeadPeerProperties(Duration.ofSeconds(10)));
        SocketOptions s = b.build().getSocketOptions();
        assertThat(s.getConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
        assertThat(s.isKeepAlive()).isTrue();
        assertThat(s.getKeepAlive().getIdle()).isEqualTo(Duration.ofSeconds(5));
        assertThat(s.getKeepAlive().getInterval()).isEqualTo(Duration.ofSeconds(1));
        assertThat(s.getKeepAlive().getCount()).isEqualTo(3);
    }

    @Test
    void springContextDefaultMatchesPlainBoot() {
        runner.run(ctx -> {
            SocketOptions s = socketOptions(ctx.getBean(LettuceConnectionFactory.class));
            assertThat(s.isKeepAlive()).isFalse();
            assertThat(s.getConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
            assertThat(hasHandler(ctx.getBean(ClientResources.class))).isFalse();
        });
        // 对照：完全不引入本配置时
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .run(ctx -> assertThat(hasHandler(ctx.getBean(ClientResources.class))).isFalse());
    }

    @Test
    void springContextWithTimeoutEnablesBoth() {
        runner.withPropertyValues("conduit.redis.dead-peer-timeout=10s").run(ctx -> {
            SocketOptions s = socketOptions(ctx.getBean(LettuceConnectionFactory.class));
            assertThat(s.isKeepAlive()).isTrue();
            assertThat(s.getConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
            assertThat(hasHandler(ctx.getBean(ClientResources.class))).isTrue();
        });
    }

    @Test
    void zeroTimeoutIsDisabled() {
        runner.withPropertyValues("conduit.redis.dead-peer-timeout=0s").run(ctx -> {
            assertThat(socketOptions(ctx.getBean(LettuceConnectionFactory.class)).isKeepAlive()).isFalse();
            assertThat(hasHandler(ctx.getBean(ClientResources.class))).isFalse();
        });
    }

    static SocketOptions socketOptions(LettuceConnectionFactory f) {
        return f.getClientConfiguration().getClientOptions().orElseThrow().getSocketOptions();
    }

    /** 用资源中的 Netty 定制器初始化一个内存通道，看是否加上了死对端处理器。 */
    static boolean hasHandler(ClientResources resources) {
        EmbeddedChannel ch = new EmbeddedChannel();
        try {
            resources.nettyCustomizer().afterChannelInitialized(ch);
            return ch.pipeline().get(RedisDeadPeerConfiguration.HANDLER_NAME) != null;
        } finally {
            ch.close();
        }
    }

    @Test
    void plainResourcesHaveNoHandler() {
        ClientResources r = DefaultClientResources.create();
        try {
            assertThat(hasHandler(r)).isFalse();
        } finally {
            r.shutdown();
        }
    }
}
