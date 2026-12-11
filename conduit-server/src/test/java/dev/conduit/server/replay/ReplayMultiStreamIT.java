package dev.conduit.server.replay;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.pipeline.Backoff;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.InfluxClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.StreamRecords;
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

import static dev.conduit.server.support.InfluxTestSupport.awaitCount;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * 遥测重放跨多条总线流的集成测试（V0.5-A spec 4.1）：窗口同时覆盖当前 epoch 与上一 epoch 的多条流和旧单流，
 * 每条流各自推进游标并整体写回 cursors，续跑不重复计数，旧任务只有 cursor_id 时按旧单流断点续跑，
 * 状态里如实返回每条流的起止。流键由测试直接 XADD 构造（读取清单由对 bus 的 spy 指定）。
 */
class ReplayMultiStreamIT extends IntegrationTestBase {

    private static final List<String> STREAMS = List.of("test:replay:e2:0", "test:replay:e2:1", "test:replay:e1:0");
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
    private int sequence;

    @BeforeEach
    void setUp() {
        contextRunner.stop();
        jdbc.update("delete from telemetry_replay_job");
        cleanStreams();
        device = createDevice(defaultTenantId(), "ENABLED");
        windowStart = redisNow();
    }

    @AfterEach
    void tearDown() {
        runners.forEach(ReplayRunner::stop);
        jdbc.update("delete from telemetry_replay_job");
        cleanStreams();
        contextRunner.start();
    }

    private void cleanStreams() {
        redis.delete(STREAMS);
        redis.delete(BusLayout.LEGACY_KEY);
    }

    private long redisNow() {
        Long millis = redis.execute((RedisCallback<Long>) c -> c.serverCommands().time(TimeUnit.MILLISECONDS));
        return Objects.requireNonNull(millis, "redis time");
    }

    /** 向指定流写一条属性消息（每条的设备时间戳不同，InfluxDB 行数可据此计数），返回条目 id。 */
    private String add(String stream) {
        long ts = windowStart - 3_600_000 + (sequence++) * 1000L;
        RawMessage message = new RawMessage(device.productKey(), device.deviceKey(), MessageType.PROPERTY,
                "{\"ts\":%d,\"params\":{\"Ua\":%d.5}}".formatted(ts, sequence).getBytes(StandardCharsets.UTF_8),
                windowStart, Map.of());
        return Objects.requireNonNull(redis.opsForStream()
                .add(StreamRecords.string(RawMessageCodec.toFields(message)).withStreamKey(stream))).getValue();
    }

    /** 读取清单为 STREAMS 的 ReplayService 与执行者（旧单流 conduit:stream:up 由重放自行加入）。 */
    private ReplayRunner runner(String owner) {
        MessageBus spied = spy(bus);
        doReturn(STREAMS).when(spied).readableKeys();
        ReplayService service = new ReplayService(store, spied, ingestor, clock,
                new Backoff(Duration.ofMillis(100), Duration.ofMillis(300), 8));
        ReplayRunner r = new ReplayRunner(store, service, PROPS, clock, owner);
        runners.add(r);
        return r;
    }

    private long submit() {
        return store.insertRunning(windowStart, redisNow() + 1, "sysadmin", Instant.now()).orElseThrow().getId();
    }

    private ReplayJob job() {
        return store.latest().orElseThrow();
    }

    private ReplayJob awaitDone() {
        await().atMost(Duration.ofSeconds(30)).until(() -> job().getState() != ReplayState.RUNNING);
        return job();
    }

    @Test
    void replaySpansCurrentAndPrevEpochStreams() {
        List<String> lastIds = new ArrayList<>();
        for (String stream : STREAMS) {
            add(stream);
            lastIds.add(add(stream));
        }
        add(BusLayout.LEGACY_KEY);
        submit();
        runner("runner-a").start();

        ReplayJob done = awaitDone();

        assertThat(done.getState()).isEqualTo(ReplayState.SUCCEEDED);
        assertThat(done.getScanned()).isEqualTo(7);
        assertThat(done.getWritten()).isEqualTo(7);
        awaitCount(influx, device.deviceKey(), "Ua", 7);
        assertThat(done.cursorMap()).containsOnlyKeys(STREAMS.get(0), STREAMS.get(1), STREAMS.get(2),
                BusLayout.LEGACY_KEY);
        assertThat(done.cursorMap()).containsEntry(STREAMS.get(1), lastIds.get(1));
    }

    @Test
    void replayReportsPerStreamRange() {
        String last = null;
        add(STREAMS.get(0));
        last = add(STREAMS.get(0));
        add(STREAMS.get(2));
        submit();
        runner("runner-a").start();

        ReplayStatus status = awaitDone().toStatus();

        assertThat(status.streams()).extracting(ReplayStatus.StreamRange::stream)
                .containsExactlyInAnyOrder(STREAMS.get(0), STREAMS.get(2));
        // jsonb 不保留键序，按流键取
        ReplayStatus.StreamRange first = status.streams().stream()
                .filter(r -> r.stream().equals(STREAMS.get(0))).findFirst().orElseThrow();
        assertThat(first.from()).isEqualTo(ReplayService.startId(windowStart));
        assertThat(first.to()).isEqualTo(last);
    }

    @Test
    void replayResumesFromPerStreamCursors() {
        String firstDone = null;
        add(STREAMS.get(0));
        firstDone = add(STREAMS.get(0));
        add(STREAMS.get(1));
        add(STREAMS.get(2));
        long id = submit();
        // 前一个执行者已处理完第一条流（2 条）后宕机：租约已过期，断点只含该流
        Instant past = Instant.now().minusSeconds(60);
        store.claim("runner-dead", past, Duration.ofSeconds(1)).orElseThrow();
        assertThat(store.saveProgress(id, "runner-dead", Map.of(STREAMS.get(0), firstDone), 2, 2, 0, 0)).isTrue();
        runner("runner-b").start();

        ReplayJob done = awaitDone();

        assertThat(done.getState()).isEqualTo(ReplayState.SUCCEEDED);
        assertThat(done.getLeaseOwner()).isEqualTo("runner-b");
        assertThat(done.getScanned()).isEqualTo(4);
        assertThat(done.cursorMap()).containsEntry(STREAMS.get(0), firstDone).containsKeys(STREAMS.get(1), STREAMS.get(2));
    }

    @Test
    void legacyCursorIdJobResumes() {
        String first = add(BusLayout.LEGACY_KEY);
        add(BusLayout.LEGACY_KEY);
        add(BusLayout.LEGACY_KEY);
        long id = submit();
        // V21 之前的任务：只有 cursor_id（旧单流上已处理到第一条），cursors 为空
        jdbc.update("update telemetry_replay_job set cursor_id = ?, scanned = 1, written = 1 where id = ?", first, id);
        runner("runner-a").start();

        ReplayJob done = awaitDone();

        assertThat(done.getState()).isEqualTo(ReplayState.SUCCEEDED);
        assertThat(done.getScanned()).isEqualTo(3);
        assertThat(done.cursorMap()).containsOnlyKeys(BusLayout.LEGACY_KEY);
    }
}
