package dev.conduit.common.redis;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.event.connection.DisconnectedEvent;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 死连接检测（conduit.redis.dead-peer-timeout）集成测试：模拟对端整机失联。
 *
 * <p>做法：Redis 容器放在自建网络上，客户端直连容器 IP（不经端口映射）；把容器从网络上摘掉后，发往它的报文无人应答、
 * 也不会有 RST，与断电或网络黑洞相同（docker pause 不行：被暂停容器的内核仍会确认 TCP 报文）。之后以同一 IP 接回网络。
 * <ul>
 *   <li>启用 3 秒：请求在途时对端失联，约 3 秒内连接被断开；对端恢复后自动重连，命令重新可用。</li>
 *   <li>对照（缺省未启用）：同样的失联下 10 秒内连接仍不断开——即现状会一直挂在死连接上。</li>
 * </ul>
 */
class RedisDeadPeerIT {

    static final DockerImageName IMAGE = DockerImageName.parse("redis:7.4.2");

    Network network;
    GenericContainer<?> redis;
    String ip;
    ClientResources resources;
    LettuceConnectionFactory factory;
    StringRedisTemplate template;
    final AtomicLong disconnectedAt = new AtomicLong();
    final ExecutorService executor = Executors.newSingleThreadExecutor();

    @BeforeEach
    void startRedis() {
        network = Network.newNetwork();
        redis = new GenericContainer<>(IMAGE).withNetwork(network);
        redis.start();
        ip = redis.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
    }

    @AfterEach
    void stop() {
        executor.shutdownNow();
        if (factory != null) {
            factory.destroy();
        }
        if (resources != null) {
            resources.shutdown();
        }
        redis.stop();
        network.close();
    }

    /** 按 Spring Boot 自动配置的方式构造客户端，并套用死连接检测的两个定制器。 */
    void connect(Duration deadPeerTimeout) {
        RedisDeadPeerProperties props = new RedisDeadPeerProperties(deadPeerTimeout);
        RedisDeadPeerConfiguration cfg = new RedisDeadPeerConfiguration();
        DefaultClientResources.Builder rb = DefaultClientResources.builder();
        cfg.conduitDeadPeerClientResourcesCustomizer(props).customize(rb);
        resources = rb.build();
        resources.eventBus().get()
                .filter(DisconnectedEvent.class::isInstance)
                .subscribe(e -> disconnectedAt.compareAndSet(0, System.nanoTime()));
        ClientOptions.Builder ob = ClientOptions.builder()
                .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofSeconds(2)).build())
                .timeoutOptions(TimeoutOptions.enabled());
        cfg.conduitDeadPeerSocketOptionsCustomizer(props).customize(ob);
        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .clientResources(resources)
                .clientOptions(ob.build())
                // 命令超时取 60 秒（server 的缺省），确保断开是死连接检测造成的，而不是命令超时
                .commandTimeout(Duration.ofSeconds(60))
                .build();
        factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(ip, 6379), clientConfig);
        factory.afterPropertiesSet();
        factory.start();
        template = new StringRedisTemplate(factory);
        template.opsForValue().set("dead-peer-it", "v");
        assertThat(template.opsForValue().get("dead-peer-it")).isEqualTo("v");
    }

    DockerClient docker() {
        return DockerClientFactory.instance().client();
    }

    void blackhole() {
        docker().disconnectFromNetworkCmd().withNetworkId(network.getId())
                .withContainerId(redis.getContainerId()).withForce(true).exec();
    }

    void restore() {
        docker().connectToNetworkCmd().withNetworkId(network.getId()).withContainerId(redis.getContainerId())
                .withContainerNetwork(new ContainerNetwork().withIpamConfig(new ContainerNetwork.Ipam().withIpv4Address(ip)))
                .exec();
    }

    /** 在后台发一条命令，使连接上有未答请求（真实场景中流水线与租约续期持续在发）。 */
    CompletableFuture<String> inFlightGet() {
        return CompletableFuture.supplyAsync(() -> template.opsForValue().get("dead-peer-it"), executor);
    }

    @Test
    void enabledDetectsBlackholedPeerAndReconnects() throws Exception {
        connect(Duration.ofSeconds(3));
        blackhole();
        long t0 = System.nanoTime();
        CompletableFuture<String> pending = inFlightGet();

        long deadline = t0 + TimeUnit.SECONDS.toNanos(15);
        while (disconnectedAt.get() == 0 && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(100);
        }
        assertThat(disconnectedAt.get()).as("应在约 3 秒内断开死连接").isNotZero();
        long detectMs = TimeUnit.NANOSECONDS.toMillis(disconnectedAt.get() - t0);
        System.out.println("dead-peer detected after ms=" + detectMs);
        assertThat(detectMs).isLessThan(8_000);

        restore();
        // 对端恢复后 Lettuce 自动重连：在途命令完成（重发或报错均可），新命令成功
        try {
            pending.get(60, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 在途命令在重连前可能已按失败返回，不影响结论
        }
        long recoverDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        String value = null;
        while (System.nanoTime() < recoverDeadline) {
            try {
                value = template.opsForValue().get("dead-peer-it");
                break;
            } catch (Exception e) {
                TimeUnit.MILLISECONDS.sleep(500);
            }
        }
        assertThat(value).isEqualTo("v");
    }

    @Test
    void defaultKeepsHangingOnBlackholedPeer() throws Exception {
        connect(null);
        blackhole();
        CompletableFuture<String> pending = inFlightGet();
        TimeUnit.SECONDS.sleep(10);
        assertThat(disconnectedAt.get()).as("缺省不启用时 10 秒内不断开（现状）").isZero();
        assertThat(pending).isNotDone();
        restore();
    }
}
