package dev.conduit.common.bus;

import dev.conduit.common.command.DownlinkBusProperties;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.common.command.RedisDownlinkBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 总线复制确认（conduit.bus.replica-acks）集成测试：真实的 Redis 主从（同一网络）与无从库的单机 Redis，
 * 验证开启 WAIT 后确认数不足按写失败处理、关闭时不发 WAIT。
 */
class RedisReplicaAckIT {

    static final DockerImageName IMAGE = DockerImageName.parse("redis:7.4.2");
    static Network network;
    static GenericContainer<?> master;
    static GenericContainer<?> replica;
    static GenericContainer<?> lone;
    static LettuceConnectionFactory masterFactory;
    static LettuceConnectionFactory replicaFactory;
    static LettuceConnectionFactory loneFactory;
    static StringRedisTemplate masterRedis;
    static StringRedisTemplate replicaRedis;
    static StringRedisTemplate loneRedis;

    @BeforeAll
    static void start() throws Exception {
        network = Network.newNetwork();
        master = new GenericContainer<>(IMAGE).withNetwork(network).withNetworkAliases("rmaster")
                .withExposedPorts(6379);
        master.start();
        replica = new GenericContainer<>(IMAGE).withNetwork(network).withExposedPorts(6379)
                .withCommand("redis-server", "--replicaof", "rmaster", "6379");
        replica.start();
        lone = new GenericContainer<>(IMAGE).withExposedPorts(6379);
        lone.start();
        masterFactory = factory(master);
        replicaFactory = factory(replica);
        loneFactory = factory(lone);
        masterRedis = new StringRedisTemplate(masterFactory);
        replicaRedis = new StringRedisTemplate(replicaFactory);
        loneRedis = new StringRedisTemplate(loneFactory);
        // 等从库完成首次同步，再开始测试
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            String info = replicaRedis.execute((org.springframework.data.redis.core.RedisCallback<String>) c ->
                    c.serverCommands().info("replication").getProperty("master_link_status"));
            if ("up".equals(info)) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(200);
        }
        throw new IllegalStateException("replica did not sync");
    }

    private static LettuceConnectionFactory factory(GenericContainer<?> c) {
        LettuceConnectionFactory f = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(c.getHost(), c.getMappedPort(6379)));
        f.afterPropertiesSet();
        return f;
    }

    @AfterAll
    static void stop() {
        masterFactory.destroy();
        replicaFactory.destroy();
        loneFactory.destroy();
        lone.stop();
        replica.stop();
        master.stop();
        network.close();
    }

    private static RawMessage message(String deviceKey) {
        return new RawMessage("pk1", deviceKey, MessageType.PROPERTY,
                "{\"params\":{\"Ua\":1}}".getBytes(StandardCharsets.UTF_8), 42L, Map.of("topic", "t"));
    }

    private static MessageBusProperties props(String key, int acks, Duration timeout) {
        return new MessageBusProperties(key, key + ":dead", 1000, 1000, acks, timeout);
    }

    @Test
    void publishBatchSucceedsAndEntriesAreOnReplica() {
        RedisStreamMessageBus bus = new RedisStreamMessageBus(masterRedis,
                props("ra:up", 1, Duration.ofSeconds(2)));
        List<PublishResult> results = bus.publish(List.of(message("d1"), message("d2"), message("d3")));

        assertThat(results).hasSize(3).allMatch(PublishResult::succeeded);
        Long onReplica = replicaRedis.opsForStream().size("ra:up");
        assertThat(onReplica).isEqualTo(3L);
    }

    @Test
    void publishBatchFailsWhenReplicaAckMissing() {
        RedisStreamMessageBus bus = new RedisStreamMessageBus(loneRedis,
                props("ra:lone", 1, Duration.ofMillis(200)));
        List<PublishResult> results = bus.publish(List.of(message("d1"), message("d2")));

        assertThat(results).hasSize(2).noneMatch(PublishResult::succeeded);
        assertThat(results).allSatisfy(r ->
                assertThat(r.failure()).hasMessageContaining("replica ack 0/1"));
    }

    /** 按布局分流后的批横跨多条流：WAIT 仍在同一 pipeline 末尾，确认不足时整批（各条流的条目）都失败。 */
    @Test
    void multiStreamBatchFailsWhenReplicaAckMissing() {
        BusLayout layout = new BusLayout(7, 2, null, null, 1L);
        BusLayoutHolder holder = new BusLayoutHolder(new RedisBusLayoutStore(loneRedis));
        holder.apply(layout);
        RedisStreamMessageBus bus = new RedisStreamMessageBus(loneRedis,
                props("ra:multi", 1, Duration.ofMillis(200)), holder);
        String a = deviceOnStream(layout, 0);
        String b = deviceOnStream(layout, 1);

        List<PublishResult> results = bus.publish(List.of(message(a), message(b), message(a)));

        assertThat(results).hasSize(3).noneMatch(PublishResult::succeeded);
        assertThat(results).allSatisfy(r ->
                assertThat(r.failure()).hasMessageContaining("replica ack 0/1"));
        // 消息其实已写入主库的两条流（确认不足按写失败返回，上游重投）
        assertThat(loneRedis.opsForStream().size(layout.streamKey(0))).isEqualTo(2L);
        assertThat(loneRedis.opsForStream().size(layout.streamKey(1))).isEqualTo(1L);
    }

    /** 多流批在有从库时成功，且各条流都已复制到从库。 */
    @Test
    void multiStreamBatchSucceedsWithReplica() {
        BusLayout layout = new BusLayout(8, 2, null, null, 1L);
        BusLayoutHolder holder = new BusLayoutHolder(new RedisBusLayoutStore(masterRedis));
        holder.apply(layout);
        RedisStreamMessageBus bus = new RedisStreamMessageBus(masterRedis,
                props("ra:multi-ok", 1, Duration.ofSeconds(2)), holder);

        List<PublishResult> results = bus.publish(List.of(message(deviceOnStream(layout, 0)),
                message(deviceOnStream(layout, 1))));

        assertThat(results).hasSize(2).allMatch(PublishResult::succeeded);
        assertThat(replicaRedis.opsForStream().size(layout.streamKey(0))).isEqualTo(1L);
        assertThat(replicaRedis.opsForStream().size(layout.streamKey(1))).isEqualTo(1L);
    }

    private static String deviceOnStream(BusLayout layout, int i) {
        for (int n = 0; n < 10_000; n++) {
            String dk = "dev-" + n;
            if (layout.keyFor(dk).equals(layout.streamKey(i))) {
                return dk;
            }
        }
        throw new IllegalStateException("no device for stream " + i);
    }

    @Test
    void singlePublishThrowsWhenReplicaAckMissing() {
        RedisStreamMessageBus bus = new RedisStreamMessageBus(loneRedis,
                props("ra:single", 1, Duration.ofMillis(200)));
        assertThatThrownBy(() -> bus.publish(message("d1")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("replica ack 0/1");
    }

    /** 单条 publish 的 WAIT 阻塞期间，同一模板上的其他命令不得被拖慢（WAIT 不能占住共享连接）。 */
    @Test
    void singlePublishWaitDoesNotStallOtherCommands() throws Exception {
        RedisStreamMessageBus bus = new RedisStreamMessageBus(loneRedis,
                props("ra:stall", 1, Duration.ofMillis(1500)));
        loneRedis.opsForValue().set("ra:probe", "x");
        java.util.concurrent.CompletableFuture<Throwable> publishing = java.util.concurrent.CompletableFuture
                .supplyAsync(() -> {
                    try {
                        bus.publish(message("d1"));
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                });
        TimeUnit.MILLISECONDS.sleep(300);
        long start = System.nanoTime();
        assertThat(loneRedis.opsForValue().get("ra:probe")).isEqualTo("x");
        long getMillis = (System.nanoTime() - start) / 1_000_000;
        assertThat(publishing).as("publish 仍在等 WAIT").isNotDone();
        assertThat(getMillis).as("GET 耗时").isLessThan(500);
        assertThat(publishing.get(5, TimeUnit.SECONDS)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void zeroReplicaAcksSendsNoWait() {
        loneRedis.execute((org.springframework.data.redis.core.RedisCallback<Void>) c -> {
            c.serverCommands().resetConfigStats();
            return null;
        });
        RedisStreamMessageBus bus = new RedisStreamMessageBus(loneRedis,
                props("ra:zero", 0, Duration.ofMillis(200)));
        List<PublishResult> results = bus.publish(List.of(message("d1"), message("d2")));
        bus.publish(message("d3"));

        assertThat(results).allMatch(PublishResult::succeeded);
        String stats = loneRedis.execute((org.springframework.data.redis.core.RedisCallback<String>) c ->
                String.valueOf(c.serverCommands().info("commandstats")));
        assertThat(stats).doesNotContain("cmdstat_wait");
    }

    @Test
    void downlinkPublishThrowsWhenReplicaAckMissing() {
        RedisDownlinkBus bus = new RedisDownlinkBus(loneRedis, new DownlinkBusProperties("ra:down", 1000),
                1, Duration.ofMillis(200));
        DownlinkCommand command = new DownlinkCommand("c-1", "pk1", "dk1", "t", "{}", 2L);
        assertThatThrownBy(() -> bus.publish(command))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("replica ack 0/1");
    }
}
