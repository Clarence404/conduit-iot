package dev.conduit.server.replay;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.pipeline.Backoff;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.InfluxClient;
import dev.conduit.server.telemetry.TelemetryUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static dev.conduit.server.support.InfluxTestSupport.awaitCount;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * 重放执行者集成测试（分布式部署 spec 6.5）：执行者宕机后由另一执行者从断点续跑；一批内退避重试期间心跳持续续期、
 * 他人认领不到；没有存活执行者时的取消由下一个认领者结束为 CANCELLED。
 * 流中预置 1,200 条属性消息（3 批）；执行者手工构造（租约 2 秒、心跳 500 毫秒、轮询 200 毫秒），
 * 上下文中的执行者在测试期间停掉，避免它参与认领。
 */
class ReplayRunnerIT extends IntegrationTestBase {

    private static final int MESSAGES = 1200;
    private static final ReplayProperties PROPS =
            new ReplayProperties(Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ofMillis(500));

    @Autowired
    MessageBus bus;

    @Autowired
    TelemetryIngestor ingestor;

    @Autowired
    InfluxClient influx;

    @Autowired
    ReplayJobStore store;

    @Autowired
    Clock clock;

    @Autowired
    ReplayRunner contextRunner;

    private final List<ReplayRunner> runners = new ArrayList<>();
    private TestDevice device;
    private long windowStart;
    private long windowEnd;

    @BeforeEach
    void setUp() {
        contextRunner.stop();
        jdbc.update("delete from telemetry_replay_job");
        device = createDevice(defaultTenantId(), "ENABLED");
        windowStart = redisNow();
        long ts = windowStart - 3_600_000;
        for (int i = 0; i < MESSAGES; i++) {
            bus.publish(new RawMessage(device.productKey(), device.deviceKey(), MessageType.PROPERTY,
                    "{\"ts\":%d,\"params\":{\"Ua\":%d.5}}".formatted(ts + i * 1000L, i).getBytes(StandardCharsets.UTF_8),
                    windowStart, Map.of()));
        }
        windowEnd = redisNow() + 1;
    }

    @AfterEach
    void tearDown() {
        runners.forEach(ReplayRunner::stop);
        jdbc.update("delete from telemetry_replay_job");
        contextRunner.start();
    }

    /** Redis 服务器当前毫秒时间（条目 id 由 Redis 时钟生成，见 ReplayIT 同名方法）。 */
    private long redisNow() {
        Long millis = redis.execute((RedisCallback<Long>) c -> c.serverCommands().time(TimeUnit.MILLISECONDS));
        return Objects.requireNonNull(millis, "redis time");
    }

    /** 用给定 ingestor 与退避构造一个独立的执行者（owner 固定，便于断言谁完成了任务）。 */
    private ReplayRunner runner(String owner, TelemetryIngestor ing, Backoff backoff) {
        ReplayService service = new ReplayService(store, bus, ing, clock, backoff);
        ReplayRunner r = new ReplayRunner(store, service, PROPS, clock, owner);
        runners.add(r);
        return r;
    }

    private static Backoff fastBackoff(int attempts) {
        return new Backoff(Duration.ofMillis(100), Duration.ofMillis(300), attempts);
    }

    private long submit() {
        return store.insertRunning(windowStart, windowEnd, "sysadmin", Instant.now()).orElseThrow().getId();
    }

    private ReplayJob job() {
        return store.latest().orElseThrow();
    }

    @Test
    void resumesFromCursorAfterOwnerDies() {
        // A 写第二批时 InfluxDB「一直不可用」，停在退避里；在此期间强制停止 A（不 finish）。
        TelemetryIngestor failingSecondWrite = mock(TelemetryIngestor.class, AdditionalAnswers.delegatesTo(ingestor));
        AtomicInteger writes = new AtomicInteger();
        doAnswer(inv -> {
            if (writes.incrementAndGet() >= 2) {
                throw new TelemetryUnavailableException(new RuntimeException("模拟 InfluxDB 不可用"));
            }
            return ingestor.write(inv.getArgument(0));
        }).when(failingSecondWrite).write(anyList());
        submit();
        ReplayRunner a = runner("runner-a", failingSecondWrite, fastBackoff(1000));
        a.start();

        await().atMost(Duration.ofSeconds(20)).until(() -> job().getScanned() == 500 && writes.get() >= 2);
        a.stop();
        ReplayJob afterA = job();
        assertThat(afterA.getState()).isEqualTo(ReplayState.RUNNING);
        assertThat(afterA.getLeaseOwner()).isEqualTo("runner-a");
        assertThat(afterA.getCursorId()).isNotNull();

        ReplayRunner b = runner("runner-b", ingestor, fastBackoff(8));
        b.start();
        await().atMost(Duration.ofSeconds(30)).until(() -> job().getState() != ReplayState.RUNNING);

        ReplayJob done = job();
        assertThat(done.getState()).isEqualTo(ReplayState.SUCCEEDED);
        assertThat(done.getLeaseOwner()).isEqualTo("runner-b");
        assertThat(done.getScanned()).isEqualTo(MESSAGES);
        assertThat(done.getWritten()).isEqualTo(MESSAGES);
        assertThat(done.getError()).isNull();
        awaitCount(influx, device.deviceKey(), "Ua", MESSAGES);
    }

    @Test
    void leaseKeepsRenewingWhileBatchIsBackingOff() {
        // A 写第二批时连续 3 秒可恢复失败（长于 2 秒租约）；心跳必须在退避期间续期，B 认领不到。
        TelemetryIngestor flaky = mock(TelemetryIngestor.class, AdditionalAnswers.delegatesTo(ingestor));
        AtomicInteger writes = new AtomicInteger();
        AtomicLong failUntil = new AtomicLong();
        AtomicBoolean failed = new AtomicBoolean();
        doAnswer(inv -> {
            if (writes.incrementAndGet() >= 2) {
                failUntil.compareAndSet(0, System.currentTimeMillis() + 3000);
                if (System.currentTimeMillis() < failUntil.get()) {
                    failed.set(true);
                    throw new TelemetryUnavailableException(new RuntimeException("模拟 InfluxDB 短暂不可用"));
                }
            }
            return ingestor.write(inv.getArgument(0));
        }).when(flaky).write(anyList());
        submit();
        ReplayRunner a = runner("runner-a", flaky, fastBackoff(100));
        a.start();
        await().atMost(Duration.ofSeconds(20)).until(failed::get);
        ReplayRunner b = runner("runner-b", ingestor, fastBackoff(8));
        b.start();

        List<String> owners = new ArrayList<>();
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).until(() -> {
            ReplayJob j = job();
            owners.add(j.getLeaseOwner());
            return j.getState() != ReplayState.RUNNING;
        });

        ReplayJob done = job();
        assertThat(done.getState()).isEqualTo(ReplayState.SUCCEEDED);
        assertThat(owners).containsOnly("runner-a");
        assertThat(done.getLeaseOwner()).isEqualTo("runner-a");
        assertThat(done.getScanned()).isEqualTo(MESSAGES);
        awaitCount(influx, device.deviceKey(), "Ua", MESSAGES);
    }

    @Test
    void cancelRequestedWithoutLiveOwnerEndsCancelled() {
        long id = submit();
        assertThat(store.requestCancel()).isTrue();

        runner("runner-b", ingestor, fastBackoff(8)).start();
        await().atMost(Duration.ofSeconds(10)).until(() -> job().getState() != ReplayState.RUNNING);

        ReplayJob done = job();
        assertThat(done.getId()).isEqualTo(id);
        assertThat(done.getState()).isEqualTo(ReplayState.CANCELLED);
        assertThat(done.getScanned()).isZero();
        assertThat(done.getFinishedAt()).isNotNull();
    }
}
