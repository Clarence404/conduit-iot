package dev.conduit.transport.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettucePoolingClientConfiguration;

/**
 * 校验本服务的 application.yml 启用了 Lettuce 连接池。
 *
 * <p>没有连接池时，Spring Data Redis 的阻塞命令（带 BLOCK 的 XREADGROUP）每次都新建并关闭一条专用连接，
 * 实测轻载下即每秒新建约 31 条连接；有池时专用连接从池中借还。
 */
class RedisPoolConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class));

    @Test
    void applicationYmlEnablesLettucePool() {
        runner.run(ctx -> {
            LettuceConnectionFactory factory = ctx.getBean(LettuceConnectionFactory.class);
            assertThat(factory.getClientConfiguration()).isInstanceOf(LettucePoolingClientConfiguration.class);
            GenericObjectPoolConfig<?> pool =
                    ((LettucePoolingClientConfiguration) factory.getClientConfiguration()).getPoolConfig();
            assertThat(pool.getMaxTotal()).isEqualTo(8);
            assertThat(pool.getMaxIdle()).isEqualTo(8);
        });
    }
}
