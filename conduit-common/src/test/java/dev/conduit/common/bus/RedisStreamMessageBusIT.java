package dev.conduit.common.bus;

import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class RedisStreamMessageBusIT {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7.4.2")).withExposedPorts(6379);

    static LettuceConnectionFactory connectionFactory;
    static StringRedisTemplate redis;

    static final String GROUP = "test-group";
    MessageBus bus;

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
        bus = new RedisStreamMessageBus(redis,
                new MessageBusProperties("test:up", "test:dead", 1000, 1000, 0, java.time.Duration.ofSeconds(1)));
        bus.ensureGroup(GROUP);
    }

    private static RawMessage message(String deviceKey) {
        return new RawMessage("pk1", deviceKey, MessageType.PROPERTY,
                "{\"params\":{\"Ua\":1}}".getBytes(StandardCharsets.UTF_8), 42L, Map.of("topic", "t"));
    }

    @Test
    void publishesBatchInOrderAndReturnsOneResultPerMessage() {
        List<RawMessage> messages = List.of(
                new RawMessage("pk", "dev-1", MessageType.PROPERTY, "{\"a\":1}".getBytes(StandardCharsets.UTF_8),
                        1_000L, Map.of("topic", "t1")),
                new RawMessage("pk", "dev-2", MessageType.PROPERTY, "{\"a\":2}".getBytes(StandardCharsets.UTF_8),
                        2_000L, Map.of("topic", "t2")));

        List<PublishResult> results = bus.publish(messages);

        assertThat(results).hasSize(2);
        assertThat(results).allMatch(PublishResult::succeeded);
        // 条目 id 单调递增，确认写入顺序与入参一致
        assertThat(results.get(0).id()).isLessThan(results.get(1).id());

        bus.ensureGroup("g-batch");
        List<Delivery> read = bus.read("g-batch", "c1", 10, Duration.ofSeconds(1));
        assertThat(read).extracting(d -> d.message().deviceKey()).containsExactly("dev-1", "dev-2");
    }

    @Test
    void batchReturnsPerMessageFailuresInsteadOfThrowingWhenXaddFails() {
        // 把上行流的 key 写成普通字符串，使整批 XADD 都返回 WRONGTYPE
        redis.opsForValue().set("test:up", "not-a-stream");
        try {
            List<PublishResult> results = bus.publish(List.of(message("dk1"), message("dk2")));

            assertThat(results).hasSize(2);
            assertThat(results).noneMatch(PublishResult::succeeded);
            assertThat(results).allSatisfy(r -> assertThat(r.failure()).isNotNull());
        } finally {
            redis.delete("test:up");
        }
    }

    @Test
    void emptyBatchPublishesNothing() {
        assertThat(bus.publish(List.of())).isEmpty();
    }

    @Test
    void ensureGroupIsIdempotent() {
        bus.ensureGroup(GROUP);
        bus.ensureGroup(GROUP);
    }

    @Test
    void publishedMessageIsReadOnceWithDeliveryCountOne() {
        String id = bus.publish(message("dk1"));

        List<Delivery> first = bus.read(GROUP, "c1", 10, Duration.ofMillis(100));
        List<Delivery> second = bus.read(GROUP, "c1", 10, Duration.ofMillis(100));

        assertThat(first).singleElement().satisfies(d -> {
            assertThat(d.id()).isEqualTo(id);
            assertThat(d.stream()).isEqualTo("test:up");
            assertThat(d.deliveryCount()).isEqualTo(1);
            assertThat(d.message()).usingRecursiveComparison().isEqualTo(message("dk1"));
        });
        assertThat(second).isEmpty();
    }

    @Test
    void unackedMessageCanBeClaimedWithIncreasedDeliveryCount() {
        bus.publish(message("dk1"));
        bus.read(GROUP, "crashed", 10, Duration.ofMillis(100));

        List<Delivery> claimed = bus.claimStale(GROUP, "c2", Duration.ZERO, 10);

        assertThat(claimed).singleElement()
                .satisfies(d -> assertThat(d.deliveryCount()).isEqualTo(2));
    }

    @Test
    void claimSkipsMessagesNotIdleLongEnough() {
        bus.publish(message("dk1"));
        bus.read(GROUP, "c1", 10, Duration.ofMillis(100));

        assertThat(bus.claimStale(GROUP, "c2", Duration.ofMinutes(5), 10)).isEmpty();
    }

    @Test
    void ackedMessageIsNoLongerPending() {
        bus.publish(message("dk1"));
        Delivery d = bus.read(GROUP, "c1", 10, Duration.ofMillis(100)).getFirst();

        bus.ack(GROUP, List.of(d));

        assertThat(bus.claimStale(GROUP, "c2", Duration.ZERO, 10)).isEmpty();
    }

    @Test
    void deadLetterStoresReasonAndAcksOriginal() {
        bus.publish(message("dk1"));
        Delivery d = bus.read(GROUP, "c1", 10, Duration.ofMillis(100)).getFirst();

        bus.deadLetter(GROUP, d, "UNKNOWN_DEVICE");

        var dead = redis.opsForStream().range("test:dead", org.springframework.data.domain.Range.unbounded());
        assertThat(dead).singleElement().satisfies(r -> {
            assertThat(r.getValue()).containsEntry("reason", "UNKNOWN_DEVICE");
            assertThat(r.getValue()).containsEntry("originalId", d.id());
            assertThat(r.getValue()).containsEntry("dk", "dk1");
            assertThat(r.getValue()).containsEntry("deliveryCount", "1");
            assertThat(r.getValue()).containsKey("failedAt");
        });
        assertThat(bus.claimStale(GROUP, "c2", Duration.ZERO, 10)).isEmpty();
    }

    @Test
    void recordDeadWritesDetailsButDoesNotAck() {
        bus.publish(message("dk1"));
        Delivery d = bus.read(GROUP, "c1", 10, Duration.ofMillis(100)).getFirst();

        bus.recordDead(d, "FIELD_REJECTED", Map.of("rejected", "[{\"field\":\"Ua\"}]", "reason", "spoofed"));

        var dead = redis.opsForStream().range("test:dead", org.springframework.data.domain.Range.unbounded());
        assertThat(dead).singleElement().satisfies(r -> {
            assertThat(r.getValue()).containsEntry("reason", "FIELD_REJECTED");
            assertThat(r.getValue()).containsEntry("rejected", "[{\"field\":\"Ua\"}]");
            assertThat(r.getValue()).containsEntry("originalId", d.id());
            assertThat(r.getValue()).containsEntry("dk", "dk1");
        });
        assertThat(bus.claimStale(GROUP, "c2", Duration.ZERO, 10)).singleElement()
                .satisfies(c -> assertThat(c.id()).isEqualTo(d.id()));
    }

    @Test
    void recordRawDeadWritesTruncatedPayloadWithoutTouchingUplink() {
        byte[] big = new byte[10 * 1024];
        java.util.Arrays.fill(big, (byte) 'x');
        RawMessage raw = new RawMessage("gwpk", "gw-0001", MessageType.PROPERTY, big, 42L,
                Map.of("topic", "conduit/gwpk/gw-0001/up/sub/property"));

        bus.recordRawDead(raw, "INVALID_GATEWAY_BATCH", Map.of("detail", "TOO_MANY_ENTRIES", "gateway", "gw-0001"));

        var dead = redis.opsForStream().range("test:dead", org.springframework.data.domain.Range.unbounded());
        assertThat(dead).singleElement().satisfies(r -> {
            assertThat(r.getValue()).containsEntry("reason", "INVALID_GATEWAY_BATCH");
            assertThat(r.getValue()).containsEntry("detail", "TOO_MANY_ENTRIES");
            assertThat(r.getValue()).containsEntry("gateway", "gw-0001");
            assertThat(r.getValue()).containsEntry("dk", "gw-0001");
            assertThat(r.getValue()).containsEntry("attr.topic", "conduit/gwpk/gw-0001/up/sub/property");
            assertThat(r.getValue()).containsEntry("payloadTruncated", "true");
            assertThat(java.util.Base64.getDecoder().decode((String) r.getValue().get("payload"))).hasSize(4096);
        });
        assertThat(bus.read(GROUP, "c1", 10, Duration.ofMillis(50))).isEmpty();
    }

    @Test
    void readReturnsEmptyListWhenNothingArrives() {
        assertThat(bus.read(GROUP, "c1", 10, Duration.ofMillis(50))).isEmpty();
    }

    @Test
    void claimStaleIsNotStarvedByRecentlyClaimedEntriesAtHeadOfPending() throws InterruptedException {
        bus.publish(message("dk1"));
        bus.publish(message("dk2"));
        String staleId = bus.publish(message("dk3"));
        bus.read(GROUP, "a", 10, Duration.ofMillis(100));
        Thread.sleep(400);
        // re-claim the first two: they keep their IDs at the head of the PEL but their idle time resets
        assertThat(bus.claimStale(GROUP, "b", Duration.ZERO, 2)).hasSize(2);

        List<Delivery> claimed = bus.claimStale(GROUP, "c", Duration.ofMillis(300), 2);

        assertThat(claimed).singleElement().satisfies(d -> {
            assertThat(d.id()).isEqualTo(staleId);
            assertThat(d.deliveryCount()).isEqualTo(2);
        });
    }

    @Test
    void publishTrimsStreamApproximately() {
        MessageBus small = new RedisStreamMessageBus(redis,
                new MessageBusProperties("test:up", "test:dead", 10, 1000, 0, java.time.Duration.ofSeconds(1)));

        for (int i = 0; i < 500; i++) {
            small.publish(message("dk" + i));
        }

        assertThat(redis.opsForStream().size("test:up")).isLessThan(200);
    }

    @Test
    void deadLetterStreamIsTrimmedApproximately() {
        MessageBus small = new RedisStreamMessageBus(redis,
                new MessageBusProperties("test:up", "test:dead", 100000, 10, 0, java.time.Duration.ofSeconds(1)));
        small.ensureGroup(GROUP);
        for (int i = 0; i < 500; i++) {
            small.publish(message("dk" + i));
        }
        for (Delivery d : small.read(GROUP, "c1", 500, Duration.ofMillis(100))) {
            small.deadLetter(GROUP, d, "UNKNOWN_DEVICE");
        }

        assertThat(redis.opsForStream().size("test:dead")).isLessThan(200);
    }

    @Test
    void rangeReturnsTheEntriesBetweenTwoIdsInclusive() {
        String first = bus.publish(message("d1"));
        String second = bus.publish(message("d2"));
        bus.publish(message("d3"));

        List<Delivery> entries = bus.range("test:up", first, second, 100);

        assertThat(entries).extracting(Delivery::id).containsExactly(first, second);
        assertThat(entries.getFirst().message().deviceKey()).isEqualTo("d1");
        assertThat(entries.getFirst().fields()).containsEntry("dk", "d1");
    }

    @Test
    void rangeMarksEntriesAsNotDeliveredThroughAGroup() {
        String id = bus.publish(message("d1"));

        assertThat(bus.range("test:up", id, id, 100)).singleElement()
                .extracting(Delivery::deliveryCount).isEqualTo(0L);
    }

    @Test
    void rangeHonoursTheCountLimit() {
        String first = bus.publish(message("d1"));
        String second = bus.publish(message("d2"));
        bus.publish(message("d3"));

        assertThat(bus.range("test:up", "0-0", "99999999999999-0", 2))
                .extracting(Delivery::id).containsExactly(first, second);
    }

    @Test
    void rangeDoesNotConsumeTheEntries() {
        bus.publish(message("d1"));
        bus.publish(message("d2"));

        assertThat(bus.range("test:up", "0-0", "99999999999999-0", 100)).hasSize(2);
        assertThat(bus.read(GROUP, "c1", 10, Duration.ofMillis(100))).hasSize(2);
    }

    @Test
    void rangeWithMaxSequenceEndIncludesEntriesOfThatMillisecond() {
        String id = bus.publish(message("d1"));
        String ms = id.substring(0, id.indexOf('-'));

        assertThat(bus.range("test:up", ms + "-0", ms + "-18446744073709551615", 10))
                .extracting(Delivery::id).containsExactly(id);
    }

    @Test
    void rangeCoveringNoEntriesReturnsEmptyList() {
        assertThat(bus.range("test:up", "0-0", "99999999999999-0", 10)).isEmpty();

        String id = bus.publish(message("d1"));
        long ms = Long.parseLong(id.substring(0, id.indexOf('-')));
        assertThat(bus.range("test:up", (ms + 1000) + "-0", (ms + 2000) + "-0", 10)).isEmpty();
    }

    // ---------------------------------------------------------------- 按布局分流（V0.5-A）

    /** 构造持有给定布局的总线；layout 为 null 表示尚无布局。 */
    private MessageBus layoutBus(BusLayout layout, long maxLen) {
        BusLayoutHolder holder = new BusLayoutHolder(new RedisBusLayoutStore(redis));
        if (layout != null) {
            holder.apply(layout);
        }
        return new RedisStreamMessageBus(redis,
                new MessageBusProperties("test:up", "test:dead", maxLen, 1000, 0, Duration.ofSeconds(1)), holder);
    }

    /** 找一个在给定布局下落在第 i 条流的设备 Key。 */
    private static String deviceOnStream(BusLayout layout, int i) {
        for (int n = 0; n < 10_000; n++) {
            String dk = "dev-" + n;
            if (layout.keyFor(dk).equals(layout.streamKey(i))) {
                return dk;
            }
        }
        throw new IllegalStateException("no device for stream " + i);
    }

    private long size(String key) {
        Long n = redis.opsForStream().size(key);
        return n == null ? 0 : n;
    }

    @Test
    void batchSplitsByDeviceSlot() {
        BusLayout layout = new BusLayout(1, 2, null, null, 1L);
        MessageBus b = layoutBus(layout, 1000);
        String a = deviceOnStream(layout, 0);
        String c = deviceOnStream(layout, 1);

        List<PublishResult> results = b.publish(List.of(message(a), message(c), message(a)));

        assertThat(results).hasSize(3).allMatch(PublishResult::succeeded);
        assertThat(redis.opsForStream().range(layout.streamKey(0), org.springframework.data.domain.Range.unbounded()))
                .extracting(r -> r.getId().getValue())
                .containsExactly(results.get(0).id(), results.get(2).id());
        assertThat(redis.opsForStream().range(layout.streamKey(1), org.springframework.data.domain.Range.unbounded()))
                .extracting(r -> r.getId().getValue())
                .containsExactly(results.get(1).id());
        assertThat(size("test:up")).isZero();
        // 单条发布同样按设备分流
        String single = b.publish(message(c));
        assertThat(redis.opsForStream().range(layout.streamKey(1), org.springframework.data.domain.Range.unbounded()))
                .extracting(r -> r.getId().getValue()).contains(single);
    }

    @Test
    void partialFailureAcrossStreamsMapsPerEntry() {
        BusLayout layout = new BusLayout(1, 2, null, null, 1L);
        MessageBus b = layoutBus(layout, 1000);
        String a = deviceOnStream(layout, 0);
        String c = deviceOnStream(layout, 1);
        redis.opsForValue().set(layout.streamKey(1), "not-a-stream");

        List<PublishResult> results = b.publish(List.of(message(a), message(c), message(a)));

        assertThat(results).hasSize(3);
        assertThat(results.get(0).succeeded()).isTrue();
        assertThat(results.get(1).succeeded()).isFalse();
        assertThat(results.get(1).failure()).isNotNull();
        assertThat(results.get(2).succeeded()).isTrue();
        assertThat(redis.opsForStream().range(layout.streamKey(0), org.springframework.data.domain.Range.unbounded()))
                .extracting(r -> r.getId().getValue())
                .containsExactly(results.get(0).id(), results.get(2).id());
    }

    @Test
    void retryAfterSwitchGoesToNewStream() {
        BusLayout e1 = new BusLayout(1, 2, null, null, 1L);
        BusLayoutHolder holder = new BusLayoutHolder(new RedisBusLayoutStore(redis));
        holder.apply(e1);
        MessageBus b = new RedisStreamMessageBus(redis,
                new MessageBusProperties("test:up", "test:dead", 1000, 1000, 0, Duration.ofSeconds(1)), holder);
        String c = deviceOnStream(e1, 1);
        redis.opsForValue().set(e1.streamKey(1), "not-a-stream");
        assertThat(b.publish(List.of(message(c)))).noneMatch(PublishResult::succeeded);

        BusLayout e2 = new BusLayout(2, 4, 1L, 2, 2L);
        holder.apply(e2);
        List<PublishResult> retry = b.publish(List.of(message(c)));

        assertThat(retry).allMatch(PublishResult::succeeded);
        assertThat(e2.keyFor(c)).startsWith("conduit:stream:up:e2:");
        assertThat(size(e2.keyFor(c))).isEqualTo(1);
    }

    @Test
    void readSpansCurrentAndPrev() {
        BusLayout e1 = new BusLayout(1, 1, null, null, 1L);
        BusLayoutHolder holder = new BusLayoutHolder(new RedisBusLayoutStore(redis));
        holder.apply(e1);
        MessageBus b = new RedisStreamMessageBus(redis,
                new MessageBusProperties("test:up", "test:dead", 1000, 1000, 0, Duration.ofSeconds(1)), holder);
        b.publish(message("old-dev"));
        BusLayout e2 = new BusLayout(2, 2, 1L, 1, 2L);
        holder.apply(e2);
        b.publish(message("new-dev"));

        // 不显式 ensureGroup：read 首次遇到的键自动建组
        List<Delivery> got = b.read("g-span", "c1", 10, Duration.ofMillis(200));

        assertThat(got).extracting(d -> d.message().deviceKey()).containsExactlyInAnyOrder("old-dev", "new-dev");
        assertThat(got).extracting(Delivery::stream)
                .containsExactlyInAnyOrder(e1.streamKey(0), e2.keyFor("new-dev"));
        assertThat(b.readableKeys()).containsExactly(e2.streamKey(0), e2.streamKey(1), e1.streamKey(0));
        assertThat(b.read("g-span", "c1", 10, Duration.ofMillis(100))).isEmpty();
    }

    /** XREADGROUP 的 COUNT 按每条流计；总线把 count 均分到各流，一次读合计不超过 count（多条流时向上取整）。 */
    @Test
    void readAcrossStreamsKeepsTotalWithinCount() {
        BusLayout layout = new BusLayout(1, 2, null, null, 1L);
        MessageBus b = layoutBus(layout, 1000);
        List<RawMessage> messages = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            messages.add(message(deviceOnStream(layout, 0)));
            messages.add(message(deviceOnStream(layout, 1)));
        }
        b.publish(messages);

        List<Delivery> got = b.read(GROUP, "c1", 4, Duration.ofMillis(200));

        assertThat(got).hasSize(4);
        assertThat(got).extracting(Delivery::stream).containsOnly(layout.streamKey(0), layout.streamKey(1));
        assertThat(b.read(GROUP, "c1", -1, Duration.ofMillis(200))).hasSize(4);
    }

    /** 上一 epoch 的流只剩排空的余量，不参与均分：当前流的每流 COUNT 仍为 ceil(count / 当前 S)。 */
    @Test
    void prevStreamsDoNotShrinkCurrentStreamBatch() {
        BusLayout old = new BusLayout(1, 2, null, null, 1L);
        BusLayoutHolder holder = new BusLayoutHolder(new RedisBusLayoutStore(redis));
        holder.apply(old);
        MessageBus b = new RedisStreamMessageBus(redis,
                new MessageBusProperties("test:up", "test:dead", 1000, 1000, 0, Duration.ofSeconds(1)), holder);
        List<RawMessage> oldMessages = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            oldMessages.add(message(deviceOnStream(old, 0)));
            oldMessages.add(message(deviceOnStream(old, 1)));
        }
        b.publish(oldMessages);
        BusLayout current = new BusLayout(2, 2, 1L, 2, 2L);
        holder.apply(current);
        List<RawMessage> newMessages = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            newMessages.add(message(deviceOnStream(current, 0)));
            newMessages.add(message(deviceOnStream(current, 1)));
        }
        b.publish(newMessages);

        List<Delivery> got = b.read(GROUP, "c1", 4, Duration.ofMillis(200));

        // 每流 COUNT = ceil(4 / 2) = 2：两条当前流合计 4 条，不因为多了两条旧流而减半
        assertThat(got).filteredOn(d -> current.currentKeys().contains(d.stream())).hasSize(4);
        assertThat(got).filteredOn(d -> current.prevKeys().contains(d.stream())).hasSize(4);
    }

    @Test
    void readWithPrevEpochZeroIncludesLegacyStream() {
        BusLayoutHolder holder = new BusLayoutHolder(new RedisBusLayoutStore(redis));
        MessageBus b = new RedisStreamMessageBus(redis,
                new MessageBusProperties(BusLayout.LEGACY_KEY, "test:dead", 1000, 1000, 0, Duration.ofSeconds(1)),
                holder);
        b.publish(message("legacy-dev"));
        holder.apply(new BusLayout(1, 2, 0L, 1, 1L));
        b.publish(message("new-dev"));

        assertThat(b.read("g-legacy", "c1", 10, Duration.ofMillis(200)))
                .extracting(d -> d.message().deviceKey()).containsExactlyInAnyOrder("legacy-dev", "new-dev");
    }

    @Test
    void claimStaleRotatesAcrossStreams() {
        BusLayout layout = new BusLayout(1, 2, null, null, 1L);
        MessageBus b = layoutBus(layout, 1000);
        b.publish(List.of(message(deviceOnStream(layout, 0)), message(deviceOnStream(layout, 1)),
                message(deviceOnStream(layout, 0))));
        assertThat(b.read(GROUP, "crashed", 10, Duration.ofMillis(200))).hasSize(3);

        List<Delivery> first = b.claimStale(GROUP, "c2", Duration.ZERO, 1);
        List<Delivery> second = b.claimStale(GROUP, "c2", Duration.ZERO, 1);

        assertThat(first).hasSize(1);
        assertThat(second).hasSize(1);
        assertThat(first.getFirst().stream()).isNotEqualTo(second.getFirst().stream());
        assertThat(first.getFirst().deliveryCount()).isEqualTo(2);
        // 总数受 count 限制，跨流合计
        assertThat(b.claimStale(GROUP, "c3", Duration.ZERO, 2)).hasSize(2);
        assertThat(b.claimStale(GROUP, "c3", Duration.ZERO, 10)).hasSize(3);
    }

    @Test
    void ackGroupsByStream() {
        BusLayout layout = new BusLayout(1, 2, null, null, 1L);
        MessageBus b = layoutBus(layout, 1000);
        b.publish(List.of(message(deviceOnStream(layout, 0)), message(deviceOnStream(layout, 1))));
        List<Delivery> got = b.read(GROUP, "c1", 10, Duration.ofMillis(200));
        assertThat(got).hasSize(2);

        b.ack(GROUP, got);
        b.ack(GROUP, List.of());

        assertThat(b.claimStale(GROUP, "c2", Duration.ZERO, 10)).isEmpty();
        assertThat(redis.opsForStream().pending(layout.streamKey(0), GROUP).getTotalPendingMessages()).isZero();
        assertThat(redis.opsForStream().pending(layout.streamKey(1), GROUP).getTotalPendingMessages()).isZero();
    }

    @Test
    void deadLetterCarriesStream() {
        BusLayout layout = new BusLayout(1, 2, null, null, 1L);
        MessageBus b = layoutBus(layout, 1000);
        b.publish(message(deviceOnStream(layout, 1)));
        Delivery d = b.read(GROUP, "c1", 10, Duration.ofMillis(200)).getFirst();

        b.deadLetter(GROUP, d, "UNKNOWN_DEVICE");

        var dead = redis.opsForStream().range("test:dead", org.springframework.data.domain.Range.unbounded());
        assertThat(dead).singleElement().satisfies(r -> {
            assertThat(r.getValue()).containsEntry("stream", layout.streamKey(1));
            assertThat(r.getValue()).containsEntry("originalId", d.id());
        });
        assertThat(b.claimStale(GROUP, "c2", Duration.ZERO, 10)).isEmpty();
    }

    @Test
    void perStreamMaxLenIsCeilOfTotal() {
        BusLayout layout = new BusLayout(1, 2, null, null, 1L);
        MessageBus b = layoutBus(layout, 1000);
        String a = deviceOnStream(layout, 0);
        for (int batch = 0; batch < 15; batch++) {
            List<RawMessage> messages = new java.util.ArrayList<>();
            for (int i = 0; i < 200; i++) {
                messages.add(message(a));
            }
            assertThat(b.publish(messages)).allMatch(PublishResult::succeeded);
        }
        // 近似裁剪按宏节点（默认 100 条）进行：每条流保留量落在 [ceil(1000/2), ceil(1000/2) + 100]
        assertThat(size(layout.streamKey(0))).isBetween(500L, 600L);

        // 旧单流（无布局）按总量裁剪
        MessageBus legacy = layoutBus(null, 1000);
        for (int batch = 0; batch < 15; batch++) {
            List<RawMessage> messages = new java.util.ArrayList<>();
            for (int i = 0; i < 200; i++) {
                messages.add(message(a));
            }
            legacy.publish(messages);
        }
        assertThat(size("test:up")).isBetween(1000L, 1100L);
    }

    @Test
    void noLayoutWritesLegacyStreamAndWarnsOncePerMinute() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RedisStreamMessageBus.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            long[] now = {1_000_000L};
            MessageBus b = new RedisStreamMessageBus(redis,
                    new MessageBusProperties("test:up", "test:dead", 1000, 1000, 0, Duration.ofSeconds(1)),
                    new BusLayoutHolder(new RedisBusLayoutStore(redis)), () -> now[0]);

            b.publish(List.of(message("d1"), message("d2")));
            b.publish(message("d3"));
            now[0] += 30_000;
            b.publish(message("d4"));

            assertThat(size("test:up")).isEqualTo(4);
            assertThat(warnings(appender)).isEqualTo(1);

            now[0] += 31_000;
            b.publish(message("d5"));
            assertThat(warnings(appender)).isEqualTo(2);
            assertThat(b.readableKeys()).containsExactly("test:up");
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static long warnings(ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> a) {
        return a.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).count();
    }

    @Test
    void rangeReadsGivenStream() {
        BusLayout layout = new BusLayout(1, 2, null, null, 1L);
        MessageBus b = layoutBus(layout, 1000);
        String a = deviceOnStream(layout, 0);
        List<PublishResult> results = b.publish(List.of(message(a), message(deviceOnStream(layout, 1))));

        List<Delivery> entries = b.range(layout.streamKey(0), "0-0", "99999999999999-0", 10);

        assertThat(entries).singleElement().satisfies(d -> {
            assertThat(d.id()).isEqualTo(results.get(0).id());
            assertThat(d.stream()).isEqualTo(layout.streamKey(0));
            assertThat(d.message().deviceKey()).isEqualTo(a);
            assertThat(d.deliveryCount()).isZero();
        });
    }
}
