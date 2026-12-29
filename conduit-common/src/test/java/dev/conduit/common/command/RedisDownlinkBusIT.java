package dev.conduit.common.command;

import dev.conduit.common.bus.StreamConsumers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link RedisDownlinkBus} 的集成测试（Redis 容器）：发布读取、认领、确认与长度裁剪。 */
@Testcontainers
class RedisDownlinkBusIT {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4.2")).withExposedPorts(6379);

    static final String GROUP = "test-down-group";
    static final String KEY = "test:down";

    static LettuceConnectionFactory connectionFactory;
    static StringRedisTemplate redis;

    DownlinkBus bus;

    @BeforeAll
    static void connect() {
        connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
    }

    @AfterAll
    static void disconnect() {
        connectionFactory.destroy();
    }

    @BeforeEach
    void setUp() {
        redis.execute((org.springframework.data.redis.core.RedisCallback<Void>) c -> {
            c.serverCommands().flushAll();
            return null;
        });
        bus = new RedisDownlinkBus(redis, new DownlinkBusProperties(KEY, 1000));
        bus.ensureGroup(GROUP);
        bus.ensureGroup(GROUP); // 幂等：BUSYGROUP 被忽略
    }

    private static DownlinkCommand cmd(String id) {
        return new DownlinkCommand(id, "pk1", "dev-1", "down/service", "{\"id\":\"" + id + "\"}", 99L);
    }

    @Test
    void publishThenReadReturnsSameCommand() {
        String id = bus.publish(cmd("c-1"));
        List<DownlinkDelivery> got = bus.read(GROUP, "a", 10, Duration.ofMillis(200));
        assertThat(got).hasSize(1);
        assertThat(got.get(0).id()).isEqualTo(id);
        assertThat(got.get(0).command()).isEqualTo(cmd("c-1"));
        assertThat(got.get(0).deliveryCount()).isEqualTo(1);
    }

    @Test
    void shadowKindRoundTrips() {
        DownlinkCommand shadow = new DownlinkCommand("s-1", "pk1", "dev-1", "down/shadow", "{}", 99L,
                DownlinkCommand.Kind.SHADOW);
        bus.publish(shadow);
        List<DownlinkDelivery> got = bus.read(GROUP, "a", 10, Duration.ofMillis(200));
        assertThat(got).singleElement().satisfies(d -> assertThat(d.command()).isEqualTo(shadow));
    }

    @Test
    void entryWithoutKindReadsAsCommand() {
        // 旧版 server 写的条目没有 kind 字段
        bus.publish(cmd("c-1"));
        List<DownlinkDelivery> got = bus.read(GROUP, "a", 10, Duration.ofMillis(200));
        assertThat(got).singleElement()
                .satisfies(d -> assertThat(d.command().kind()).isEqualTo(DownlinkCommand.Kind.COMMAND));
    }

    @Test
    void aMalformedEntryIsAckedAndSkippedWithoutPoisoningTheBatch() {
        bus.publish(cmd("c-1"));
        redis.opsForStream().add(KEY, java.util.Map.of("cid", "c-bad", "pk", "pk1"));
        bus.publish(cmd("c-2"));

        List<DownlinkDelivery> got = bus.read(GROUP, "a", 10, Duration.ofMillis(200));

        assertThat(got).extracting(d -> d.command().commandId()).containsExactly("c-1", "c-2");
        // 坏条目已被 ack，不会留在待确认列表里被反复认领
        assertThat(redis.opsForStream().pending(KEY, GROUP).getTotalPendingMessages()).isEqualTo(2);
        bus.ack(GROUP, got.stream().map(DownlinkDelivery::id).toList());
        assertThat(bus.claimStale(GROUP, "b", Duration.ZERO, 10)).isEmpty();
    }

    @Test
    void aMalformedClaimedEntryIsAckedAndSkipped() {
        redis.opsForStream().add(KEY, java.util.Map.of("cid", "c-bad", "expiresAt", "x"));
        bus.publish(cmd("c-1"));
        // 模拟旧版本读到坏条目后未 ack 就崩溃：直接用 XREADGROUP 读走，留在待确认列表
        redis.opsForStream().read(org.springframework.data.redis.connection.stream.Consumer.from(GROUP, "old"),
                org.springframework.data.redis.connection.stream.StreamReadOptions.empty().count(10),
                org.springframework.data.redis.connection.stream.StreamOffset.create(KEY,
                        org.springframework.data.redis.connection.stream.ReadOffset.lastConsumed()));

        List<DownlinkDelivery> claimed = bus.claimStale(GROUP, "b", Duration.ZERO, 10);

        assertThat(claimed).extracting(d -> d.command().commandId()).containsExactly("c-1");
        assertThat(redis.opsForStream().pending(KEY, GROUP).getTotalPendingMessages()).isEqualTo(1);
    }

    @Test
    void unackedEntryIsClaimedByAnotherConsumerWithCountTwo() {
        bus.publish(cmd("c-1"));
        bus.read(GROUP, "a", 10, Duration.ofMillis(200));
        List<DownlinkDelivery> claimed = bus.claimStale(GROUP, "b", Duration.ZERO, 10);
        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).command()).isEqualTo(cmd("c-1"));
        assertThat(claimed.get(0).deliveryCount()).isEqualTo(2);
    }

    @Test
    void ackedEntryIsNotClaimed() {
        bus.publish(cmd("c-1"));
        List<DownlinkDelivery> got = bus.read(GROUP, "a", 10, Duration.ofMillis(200));
        bus.ack(GROUP, got.stream().map(DownlinkDelivery::id).toList());
        assertThat(bus.claimStale(GROUP, "b", Duration.ZERO, 10)).isEmpty();
    }

    @Test
    void streamLengthIsApproximatelyBoundedByMaxLen() {
        DownlinkBus small = new RedisDownlinkBus(redis, new DownlinkBusProperties(KEY, 10));
        for (int i = 0; i < 500; i++) {
            small.publish(cmd("c-" + i));
        }
        Long len = redis.opsForStream().size(KEY);
        assertThat(len).isNotNull().isLessThan(500);
    }

    /** 断开请求按 500 个一条切开，读回后设备 Key 完整；平台自己的 conduit 开头的 Key 被剔除。 */
    @Test
    void disconnectRequestsRoundTripInChunks() {
        List<String> keys = new java.util.ArrayList<>(java.util.stream.IntStream.range(0, 501)
                .mapToObj(i -> "dev-" + i).toList());
        keys.add("Conduit-transport");
        DisconnectRequest.toCommands("k-1", keys, 99L).forEach(bus::publish);

        List<DownlinkDelivery> got = bus.read(GROUP, "a", 10, Duration.ofMillis(200));

        assertThat(got).hasSize(2).allSatisfy(d ->
                assertThat(d.command().kind()).isEqualTo(DownlinkCommand.Kind.DISCONNECT));
        assertThat(got.stream().flatMap(d -> DisconnectRequest.deviceKeys(d.command()).stream()))
                .containsExactlyElementsOf(keys.subList(0, 501));
    }

    /** 只删空闲且没有未确认消息的消费者：名下还有消息的不能删，刚读过的不删。 */
    @Test
    void deletesOnlyIdleConsumersWithoutPendingMessages() throws Exception {
        bus.publish(cmd("c-1"));
        bus.read(GROUP, "has-pending", 10, Duration.ofMillis(10));
        bus.publish(cmd("c-2"));
        List<DownlinkDelivery> done = bus.read(GROUP, "finished", 10, Duration.ofMillis(10));
        bus.ack(GROUP, done.stream().map(DownlinkDelivery::id).toList());
        Thread.sleep(300);
        bus.publish(cmd("c-3"));
        List<DownlinkDelivery> recent = bus.read(GROUP, "active", 10, Duration.ofMillis(10));
        bus.ack(GROUP, recent.stream().map(DownlinkDelivery::id).toList());

        assertThat(StreamConsumers.deleteIdle(redis, KEY, Duration.ofMillis(250))).isEqualTo(1);

        assertThat(redis.opsForStream().consumers(KEY, GROUP).stream().map(c -> c.consumerName()))
                .containsExactlyInAnyOrder("has-pending", "active");
        assertThat(redis.opsForStream().pending(KEY, GROUP).getTotalPendingMessages()).isEqualTo(1);
        assertThat(StreamConsumers.deleteIdle(redis, "no-such-stream", Duration.ZERO)).isZero();
    }
}
