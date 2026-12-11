package dev.conduit.server.bus;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.BusLayoutHolder;
import dev.conduit.common.bus.BusLayoutStore;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.MessageBusProperties;
import dev.conduit.common.bus.RedisBusLayoutStore;
import dev.conduit.common.bus.RedisStreamMessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.pipeline.PipelineProcessor;
import dev.conduit.server.pipeline.PipelineProperties;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.pipeline.PipelineWorker;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.LatestValueStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.testcontainers.containers.GenericContainer;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 总线布局服务的集成测试（V0.5-A spec 3.1、3.3、4、9）：初始化（全新安装 / 从旧单流升级）、封口判据、
 * 旧流在保留期后删除、迟到写入的入库与计数、布局就绪前流水线等待。
 * <p>
 * 每个用例用自己的布局持有者、总线与服务实例（不碰上下文里的持有者：它的 epoch 只增不减，会影响其他测试类），
 * 流水线处理器沿用上下文中的 bean（确认按投递所在的流进行，与总线实例无关）。
 */
class BusLayoutServiceIT extends IntegrationTestBase {

    private static final String MEMBERS = "conduit:transport:members";

    @Autowired
    PipelineProcessor processor;

    @Autowired
    PipelineProperties pipelineProps;

    @Autowired
    LatestValueStore latest;

    @Autowired
    @Qualifier("redis")
    GenericContainer<?> redisContainer;

    private BusLayoutStore store;
    private BusLayoutHolder holder;
    private MessageBus bus;
    private PipelineRunner runner;
    private final List<BusLayoutService> services = new ArrayList<>();

    @BeforeEach
    void setUp() {
        clean();
        store = new RedisBusLayoutStore(redis);
        holder = new BusLayoutHolder(store);
        bus = new RedisStreamMessageBus(redis, busProps(Duration.ofSeconds(1), Duration.ofSeconds(1)), holder);
        runner = new PipelineRunner(bus, pipelineProps, processor);
    }

    @AfterEach
    void tearDown() {
        services.forEach(BusLayoutService::stop);
        clean();
    }

    /** 清掉布局、切换 / 封口记录、transport 成员、全部上行分流与旧单流，以及运行时表。 */
    private void clean() {
        Set<String> keys = redis.keys("conduit:bus:layout*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
        Set<String> streams = redis.keys("conduit:stream:up*");
        if (streams != null && !streams.isEmpty()) {
            redis.delete(streams);
        }
        redis.delete(MEMBERS);
        jdbc.update("delete from rule_stream_checkpoint");
        jdbc.update("delete from rule_runtime_member");
    }

    private static MessageBusProperties busProps(Duration sealGrace, Duration prevRetention) {
        return new MessageBusProperties("conduit:stream:up", "test:dead", 1_000_000, 100_000, 0, Duration.ofSeconds(1),
                4, sealGrace, prevRetention);
    }

    private BusLayoutService service(Duration sealGrace, Duration prevRetention) {
        BusLayoutService s = new BusLayoutService(store, holder, redis, jdbc, busProps(sealGrace, prevRetention),
                new BusLayoutProperties(true, Duration.ofMillis(200), Duration.ofSeconds(10)), pipelineProps,
                new SimpleMeterRegistry(), Duration.ofSeconds(15));
        services.add(s);
        return s;
    }

    private BusLayoutService service() {
        return service(Duration.ofSeconds(1), Duration.ofSeconds(1));
    }

    private long redisNow() {
        return store.redisTimeMillis();
    }

    /** 以 Redis 当前时间登记一个存活的 transport 成员（分值为心跳毫秒）。 */
    private void liveMember(String id) {
        redis.opsForZSet().add(MEMBERS, id, redisNow());
    }

    private RawMessage message(TestDevice d, double ua) {
        return new RawMessage(d.productKey(), d.deviceKey(), MessageType.PROPERTY,
                "{\"ts\":%d,\"params\":{\"Ua\":%s}}".formatted(System.currentTimeMillis(), ua)
                        .getBytes(StandardCharsets.UTF_8), System.currentTimeMillis(), Map.of());
    }

    /** 模拟旧 transport / 被隔离的 transport：不经布局，直接 XADD 到指定流。 */
    private String addTo(String stream, TestDevice d, double ua) {
        return redis.opsForStream().add(StreamRecords.newRecord().in(stream)
                .ofMap(RawMessageCodec.toFields(message(d, ua)))).getValue();
    }

    private void drain() {
        while (runner.pollOnce() > 0) {
            // keep draining
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void freshInstallInitsWithoutPrev() {
        BusLayoutService s = service();

        s.runOnce();

        BusLayout layout = s.layout().orElseThrow();
        assertThat(layout.epoch()).isEqualTo(1);
        assertThat(layout.streams()).isEqualTo(4);
        assertThat(layout.prevEpoch()).isNull();
        assertThat(holder.current()).contains(layout);
        assertThat(store.read()).contains(layout);
        assertThat(redis.hasKey(BusLayout.LEGACY_KEY)).isFalse();
    }

    @Test
    void upgradeInitsPrevZeroWhenLegacyStreamExists() {
        redis.opsForStream().add(BusLayout.LEGACY_KEY, Map.of("k", "v"));
        BusLayoutService s = service();

        s.runOnce();

        BusLayout layout = s.layout().orElseThrow();
        assertThat(layout.prevEpoch()).isZero();
        assertThat(layout.prevStreams()).isEqualTo(1);
        assertThat(bus.readableKeys()).contains(BusLayout.LEGACY_KEY);
    }

    @Test
    void upgradeInitsPrevZeroWhenTransportMembersAlive() {
        liveMember("conduit-transport-old");
        BusLayoutService s = service();

        s.runOnce();

        assertThat(redis.hasKey(BusLayout.LEGACY_KEY)).isFalse();
        assertThat(s.layout().orElseThrow().prevEpoch()).isZero();
    }

    @Test
    void sealsOnlyWhenAllLiveTransportsSwitchedAndGraceElapsed() {
        redis.opsForStream().add(BusLayout.LEGACY_KEY, Map.of("k", "v"));
        liveMember("t-1");
        liveMember("t-2");
        BusLayoutService longGrace = service(Duration.ofHours(1), Duration.ofSeconds(1));
        longGrace.runOnce();
        store.markSwitched(1, "t-1");
        store.markSwitched(1, "t-2");

        longGrace.runOnce();
        assertThat(longGrace.isSealed(0)).as("grace 未过不封口").isFalse();

        redis.delete("conduit:bus:layout:switched:1");
        store.markSwitched(1, "t-1");
        BusLayoutService s = service();
        sleep(1_200);
        liveMember("t-1");
        liveMember("t-2");
        s.runOnce();
        assertThat(s.isSealed(0)).as("t-2 尚未切换").isFalse();
        assertThat(s.state().sealedAt()).isNull();

        store.markSwitched(1, "t-2");
        s.runOnce();
        assertThat(s.isSealed(0)).isTrue();
        assertThat(store.sealedAt(0)).isPresent();
        assertThat(s.state().sealedAt()).isEqualTo(store.sealedAt(0).orElseThrow());
        assertThat(s.state().prevDeleteAfter()).isEqualTo(s.state().sealedAt() + 1_000);
    }

    @Test
    void staleTransportMemberDoesNotBlockSeal() {
        liveMember("t-1");
        redis.opsForZSet().add(MEMBERS, "t-gone", redisNow() - 60_000);
        BusLayoutService s = service();
        s.runOnce();
        store.markSwitched(1, "t-1");
        sleep(1_200);
        liveMember("t-1");

        s.runOnce();

        assertThat(s.isSealed(0)).isTrue();
    }

    @Test
    void sealsWithZeroLiveTransportsOnlyAfterGrace() {
        redis.opsForStream().add(BusLayout.LEGACY_KEY, Map.of("k", "v"));
        BusLayoutService s = service();
        s.runOnce();
        assertThat(s.isSealed(0)).isFalse();

        sleep(1_200);
        s.runOnce();

        assertThat(s.isSealed(0)).isTrue();
    }

    @Test
    void deletesPrevAfterRetentionWhenAcked() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        addTo(BusLayout.LEGACY_KEY, d, 1.5);
        BusLayoutService s = service();
        s.runOnce();
        drain();
        assertThat(latest.get(d.deviceKey())).containsKey("Ua");
        sleep(1_200);
        s.runOnce(); // 封口
        assertThat(s.isSealed(0)).isTrue();
        assertThat(redis.hasKey(BusLayout.LEGACY_KEY)).as("保留期未过").isTrue();

        sleep(1_200);
        s.runOnce();

        assertThat(redis.hasKey(BusLayout.LEGACY_KEY)).isFalse();
        assertThat(store.read().orElseThrow().prevEpoch()).isNull();
        assertThat(holder.current().orElseThrow().prevEpoch()).isNull();
        assertThat(s.state().sealedAt()).isNull();
        // 先清 prevEpoch 再删流：之后的读取不会用 MKSTREAM 把旧流重建出来
        runner.pollOnce();
        assertThat(redis.hasKey(BusLayout.LEGACY_KEY)).isFalse();
        assertThat(bus.readableKeys()).doesNotContain(BusLayout.LEGACY_KEY);
    }

    /** 实例 A 删完旧流、清掉 prevEpoch 后，实例 B 在刷新前被调用切换：B 不能把 epoch 0 的封口当成新的 epoch 1 的。 */
    @Test
    void switchOnAnotherServerRightAfterCleanupIsNotSealed() {
        redis.opsForStream().add(BusLayout.LEGACY_KEY, Map.of("k", "v"));
        BusLayoutService a = service();
        BusLayoutService b = new BusLayoutService(store, new BusLayoutHolder(store), redis, jdbc,
                busProps(Duration.ofSeconds(1), Duration.ofSeconds(1)),
                new BusLayoutProperties(true, Duration.ofMillis(200), Duration.ofSeconds(10)), pipelineProps,
                new SimpleMeterRegistry(), Duration.ofSeconds(15));
        services.add(b);
        a.runOnce();
        drain();
        sleep(1_200);
        a.runOnce();
        b.runOnce();
        assertThat(b.isSealed(0)).isTrue();
        sleep(1_200);
        a.runOnce();
        assertThat(store.read().orElseThrow().prevEpoch()).as("A 已删除旧流").isNull();

        BusLayout switched = b.switchTo(8);

        assertThat(switched.prevEpoch()).isEqualTo(1);
        assertThat(b.isSealed(1)).isFalse();
        assertThat(b.state().sealedAt()).isNull();
    }

    @Test
    void keepsPrevWhilePending() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        addTo(BusLayout.LEGACY_KEY, d, 2.5);
        BusLayoutService s = service();
        s.runOnce();
        // 读走但不确认：留在待确认列表里
        assertThat(bus.read(pipelineProps.group(), "crashed", 10, Duration.ofMillis(100))).hasSize(1);
        sleep(1_200);
        s.runOnce();
        sleep(1_200);

        s.runOnce();

        assertThat(redis.hasKey(BusLayout.LEGACY_KEY)).isTrue();
        assertThat(store.read().orElseThrow().prevEpoch()).isZero();

        // 认领处理完后才删除
        while (runner.claimOnce() > 0) {
            // keep claiming
        }
        s.runOnce();
        assertThat(redis.hasKey(BusLayout.LEGACY_KEY)).isFalse();
    }

    @Test
    void keepsPrevUntilHandedOverWhileRuntimeMembersAlive() {
        BusLayoutService s = service();
        s.runOnce();
        BusLayout switched = s.switchTo(8);
        assertThat(switched.epoch()).isEqualTo(2);
        assertThat(switched.prevEpoch()).isEqualTo(1);
        assertThat(holder.current()).contains(switched);
        drain(); // 为旧流建组
        jdbc.update("insert into rule_runtime_member (instance_id, heartbeat_at, started_at) values ('rt-1', now(), now())");
        sleep(1_200);
        s.runOnce(); // 封口
        sleep(1_200);

        s.runOnce();
        assertThat(store.read().orElseThrow().prevEpoch()).as("旧流尚未交接").isEqualTo(1);

        for (int i = 0; i < 4; i++) {
            jdbc.update("insert into rule_stream_checkpoint (epoch, stream_index, resume_id, handed_over, updated_at) "
                    + "values (1, ?, '0-0', true, now())", i);
        }
        s.runOnce();
        assertThat(store.read().orElseThrow().prevEpoch()).isNull();
        for (String key : switched.prevKeys()) {
            assertThat(redis.hasKey(key)).isFalse();
        }
    }

    @Test
    void lateWriteAfterSealIsIngestedAndCounted() {
        BusLayoutService s = service(Duration.ofSeconds(1), Duration.ofHours(1));
        s.runOnce();
        BusLayout old = s.layout().orElseThrow();
        BusLayout current = s.switchTo(8);
        drain();
        for (int i = 0; i < old.streams(); i++) {
            jdbc.update("insert into rule_stream_checkpoint (epoch, stream_index, resume_id, handed_over, updated_at) "
                    + "values (1, ?, '0-0', true, now())", i);
        }
        sleep(1_200);
        s.runOnce();
        assertThat(s.isSealed(1)).isTrue();
        assertThat(s.state().lateEpochEntries()).isZero();

        // 被隔离的 transport 恢复后按旧布局写入
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        addTo(old.keyFor(d.deviceKey()), d, 7.5);
        drain();
        assertThat(latest.get(d.deviceKey())).as("迟到写入照常入库").containsKey("Ua");

        s.runOnce();
        assertThat(s.state().lateEpochEntries()).isEqualTo(1);
        s.runOnce();
        assertThat(s.state().lateEpochEntries()).as("同一条不重复计数").isEqualTo(1);
        assertThat(current.prevEpoch()).isEqualTo(1);
    }

    @Test
    void pipelineLagGaugeIsReportedPerStream() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        BusLayoutService s = new BusLayoutService(store, holder, redis, jdbc,
                busProps(Duration.ofSeconds(1), Duration.ofSeconds(1)),
                new BusLayoutProperties(true, Duration.ofMillis(200), Duration.ofSeconds(10)), pipelineProps,
                meters, Duration.ofSeconds(15));
        services.add(s);
        s.runOnce();
        drain(); // 建组
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        bus.publish(List.of(message(d, 1), message(d, 2), message(d, 3)));

        s.collectLag();

        String key = s.layout().orElseThrow().keyFor(d.deviceKey());
        Gauge gauge = meters.find("conduit.pipeline.lag").tag("stream", key).gauge();
        assertThat(gauge).isNotNull();
        assertThat(gauge.value()).isEqualTo(3.0);
    }

    @Test
    void pipelineWaitsUntilLayoutReadable() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        BusLayoutService s = service();
        PipelineWorker worker = new PipelineWorker(runner, new PipelineProperties(true, pipelineProps.group(),
                "wait-test", 100, Duration.ofMillis(100), Duration.ofSeconds(60), Duration.ofSeconds(10), 5, 1),
                Clock.systemUTC(), s::layoutReady);
        var docker = redisContainer.getDockerClient();
        docker.pauseContainerCmd(redisContainer.getContainerId()).exec();
        boolean paused = true;
        try {
            s.start();
            worker.start();
            sleep(2_500);
            assertThat(s.layout()).as("Redis 暂停期间无法初始化").isEmpty();
            docker.unpauseContainerCmd(redisContainer.getContainerId()).exec();
            paused = false;

            await().atMost(20, TimeUnit.SECONDS).until(() -> s.layout().isPresent());
            await().atMost(10, TimeUnit.SECONDS).until(() -> holder.current().isPresent());
            bus.publish(message(d, 9.5));
            await().atMost(20, TimeUnit.SECONDS).until(() -> latest.get(d.deviceKey()).containsKey("Ua"));
        } finally {
            if (paused) {
                docker.unpauseContainerCmd(redisContainer.getContainerId()).exec();
            }
            worker.stop();
            s.stop();
        }
        // 等待期间没有读取：旧单流没有被 MKSTREAM 建出来，全新安装也就不会被误判为升级
        assertThat(redis.hasKey(BusLayout.LEGACY_KEY)).isFalse();
        assertThat(s.layout().orElseThrow().prevEpoch()).isNull();
    }
}
