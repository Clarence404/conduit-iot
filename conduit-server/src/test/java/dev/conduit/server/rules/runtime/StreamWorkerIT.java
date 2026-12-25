package dev.conduit.server.rules.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.BusSlots;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import dev.conduit.server.support.IntegrationTestBase;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 流处理线程的集成测试（真实 Redis + PostgreSQL + 计数测试处理器，spec 6）：换主后从存档继续且按（设备，ts）去重计数守恒、
 * 旧持有者的副作用被栅栏拒绝、截断记 gap、定时器随存档换主、S 翻倍时旧流封口读完后交接、新流等交接后从头读、
 * 没有存档的旧流读完再交接、未知设备跳过计数不中断。
 * <p>
 * 处理线程直接构造并在虚拟线程上运行（上下文中运行时关闭），布局与封口由测试控制，租约直接经 Mapper 认领。
 */
class StreamWorkerIT extends IntegrationTestBase {

    @Autowired
    PlatformTransactionManager txManager;
    @Autowired
    StreamLeaseMapper leases;
    @Autowired
    TelemetryIngestor ingestor;
    @Autowired
    ObjectMapper objectMapper;

    SimpleMeterRegistry meters;
    CountingProcessor counter;
    RuleRuntimeMetrics metrics;
    ProcessorRegistry registry;
    StreamReader reader;
    RuntimeDecoder decoder;
    volatile BusLayout layout;
    CheckpointTap tap = CheckpointTap.NONE;
    @Autowired
    dev.conduit.server.tenant.system.ForwardDispatchMapper forwardMapper;
    @Autowired
    dev.conduit.server.alarm.DeviceScopeCache deviceScopes;
    final Set<Long> sealed = ConcurrentHashMap.newKeySet();
    final List<StreamWorker> workers = new ArrayList<>();
    final List<Thread> threads = new ArrayList<>();
    long tenant;
    long tsBase;
    int seq;

    @BeforeEach
    void setUp() {
        clean();
        meters = new SimpleMeterRegistry();
        metrics = new RuleRuntimeMetrics(meters);
        counter = new CountingProcessor(jdbc, true);
        registry = new ProcessorRegistry(List.of(counter));
        reader = new StreamReader(redis);
        decoder = new RuntimeDecoder(ingestor, metrics, objectMapper);
        tenant = createTenant("rt");
        tsBase = System.currentTimeMillis() - 600_000;
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        workers.forEach(w -> w.requestStop(true));
        for (Thread t : threads) {
            t.join(Duration.ofSeconds(10));
        }
        clean();
    }

    private void clean() {
        Set<String> streams = redis.keys("conduit:stream:up*");
        if (streams != null && !streams.isEmpty()) {
            redis.delete(streams);
        }
        jdbc.update("delete from rule_stream_lease");
        jdbc.update("delete from rule_stream_checkpoint");
        jdbc.update("delete from rule_slot_state");
        jdbc.update("delete from rule_runtime_probe_effect");
    }

    // ------------------------------------------------------------------ 构造

    private static RuleRuntimeProperties props(Duration checkpointInterval, int checkpointMessages) {
        return props(checkpointInterval, checkpointMessages, 50);
    }

    private static RuleRuntimeProperties props(Duration checkpointInterval, int checkpointMessages, int batch) {
        return new RuleRuntimeProperties(true, Duration.ofMillis(100), Duration.ofSeconds(5), Duration.ofSeconds(15),
                Duration.ofSeconds(30), batch, checkpointInterval, checkpointMessages);
    }

    /** 以数据库为准的租约视图：每次查询本实例是否仍以该号持有。 */
    private StreamWorker.LeaseView dbLeases(String owner) {
        return new StreamWorker.LeaseView() {
            @Override
            public boolean holds(StreamRef ref, long token) {
                return Objects.equals(leases.heldToken(ref.epoch(), ref.index(), owner), token);
            }

            @Override
            public void release(StreamRef ref) {
                // 交接事务已释放租约行；生产中这里通知分配器
            }
        };
    }

    /** 不知道自己已失去租约的视图（模拟分配线程卡住），只剩数据库栅栏把关。 */
    private static StreamWorker.LeaseView blindLeases() {
        return new StreamWorker.LeaseView() {
            @Override
            public boolean holds(StreamRef ref, long token) {
                return true;
            }

            @Override
            public void release(StreamRef ref) {
            }
        };
    }

    private StreamWorker start(String owner, StreamRef ref, long token, StreamWorker.LeaseView view,
                               Duration checkpointInterval) {
        return start(owner, ref, token, view, checkpointInterval, 50_000);
    }

    private StreamWorker start(String owner, StreamRef ref, long token, StreamWorker.LeaseView view,
                               Duration checkpointInterval, int checkpointMessages) {
        return start(owner, ref, token, view, checkpointInterval, checkpointMessages, 50);
    }

    private StreamWorker start(String owner, StreamRef ref, long token, StreamWorker.LeaseView view,
                               Duration checkpointInterval, int checkpointMessages, int batch) {
        CheckpointStore store = new CheckpointStore(jdbc, txManager, leases, registry, owner);
        StreamWorker.Context ctx = new StreamWorker.Context(props(checkpointInterval, checkpointMessages, batch), reader, decoder, store, registry,
                () -> Optional.ofNullable(layout), sealed::contains, view, metrics, System::currentTimeMillis,
                Duration.ofMillis(50), tap);
        StreamWorker w = new StreamWorker(ref, token, ctx, null);
        workers.add(w);
        Thread t = Thread.ofVirtual().name("test-" + owner + "-" + ref.epoch() + "-" + ref.index()).start(w);
        threads.add(t);
        return w;
    }

    private StreamWorker start(String owner, StreamRef ref, long token) {
        return start(owner, ref, token, dbLeases(owner), Duration.ofMillis(200));
    }

    private long claim(String owner, StreamRef ref) {
        return Objects.requireNonNull(leases.claim(ref.epoch(), ref.index(), owner, 30));
    }

    /** 让当前租约过期后由 owner 认领（换主）。 */
    private long takeOver(String owner, StreamRef ref) {
        jdbc.update("update rule_stream_lease set lease_until = now() - interval '1 second' "
                + "where epoch = ? and stream_index = ?", ref.epoch(), ref.index());
        return claim(owner, ref);
    }

    /** 新建一台槽号落在「S 条流中的第 stream 条」的设备。 */
    private TestDevice device(int stream, int streams) {
        while (true) {
            TestDevice d = createDevice(tenant, "ENABLED");
            if (BusSlots.streamOf(BusSlots.slotOf(d.deviceKey()), streams) == stream) {
                return d;
            }
        }
    }

    /** 写一条属性消息，ts 由 tsOverride 或递增序号给出；返回条目 id。 */
    private String add(String key, String productKey, String deviceKey, Long tsOverride, String extraParams) {
        long ts = tsOverride != null ? tsOverride : tsBase + (seq++) * 1000L;
        String params = "\"v\":1" + (extraParams == null ? "" : "," + extraParams);
        RawMessage m = new RawMessage(productKey, deviceKey, MessageType.PROPERTY,
                "{\"ts\":%d,\"params\":{%s}}".formatted(ts, params).getBytes(StandardCharsets.UTF_8),
                System.currentTimeMillis(), Map.of());
        return Objects.requireNonNull(redis.opsForStream()
                .add(StreamRecords.string(RawMessageCodec.toFields(m)).withStreamKey(key))).getValue();
    }

    private String add(String key, TestDevice d) {
        return add(key, d.productKey(), d.deviceKey(), null, null);
    }

    private String resumeId(StreamRef ref) {
        List<String> r = jdbc.queryForList("select resume_id from rule_stream_checkpoint where epoch = ? "
                + "and stream_index = ?", String.class, ref.epoch(), ref.index());
        return r.isEmpty() ? null : r.get(0);
    }

    private boolean handedOver(StreamRef ref) {
        List<Boolean> r = jdbc.queryForList("select handed_over from rule_stream_checkpoint where epoch = ? "
                + "and stream_index = ?", Boolean.class, ref.epoch(), ref.index());
        return !r.isEmpty() && r.get(0);
    }

    private void awaitResume(StreamRef ref, String id) {
        await().atMost(Duration.ofSeconds(20)).until(() -> id.equals(resumeId(ref)));
    }

    /** 全部槽存档中，按设备去重后的属性消息数。 */
    @SuppressWarnings("unchecked")
    private Map<String, Integer> counts() {
        Map<String, Integer> out = new HashMap<>();
        jdbc.query("select slot, state from rule_slot_state", rs -> {
            SlotState s = SlotStateCodec.decode(rs.getInt("slot"), rs.getBytes("state"), registry);
            for (String dk : deviceKeysOf(s)) {
                SlotState.Entry e = s.entry(dk, CountingProcessor.ID, "c");
                if (e != null) {
                    out.merge(dk, ((TreeSet<Long>) e.state()).size(), Integer::sum);
                }
            }
        });
        return out;
    }

    private static Set<String> deviceKeysOf(SlotState s) {
        return s.devices().keySet();
    }

    private int total() {
        return counts().values().stream().mapToInt(Integer::intValue).sum();
    }

    private int effects(String prefix) {
        return jdbc.queryForObject("select count(*) from rule_runtime_probe_effect where effect_key like ?",
                Integer.class, prefix + "%");
    }

    private double counter(String name, String tag, String value) {
        Counter c = meters.find(name).tag(tag, value).counter();
        return c == null ? 0 : c.count();
    }

    // ------------------------------------------------------------------ 用例

    @Test
    void processesFromCheckpointAfterTakeover() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        List<TestDevice> devices = List.of(device(0, 1), device(0, 1), device(0, 1));
        // A 只按条数存档（每 32 条一次、不按时间）：之后处理的消息与它们的副作用都在最后一次存档之后
        StreamWorker a = start("a", ref, claim("a", ref), dbLeases("a"), Duration.ofHours(1), 32);

        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            ids.add(add(key, devices.get(i % 3)));
        }
        // 至少一次投递产生的重复条目（同设备同 ts），不产生新计数与副作用
        ids.add(add(key, devices.get(0).productKey(), devices.get(0).deviceKey(), tsBase, null));
        ids.add(add(key, devices.get(1).productKey(), devices.get(1).deviceKey(), tsBase + 1000, null));
        // 恰好满 32 条存档一次；之后的 30 条不足以再触发，一定停在存档之后
        awaitResume(ref, ids.getLast());
        for (int i = 0; i < 30; i++) {
            ids.add(add(key, devices.get(i % 3)));
        }
        // A 已应用全部 62 条（60 个副作用已提交），但最后一次存档停在中途
        await().atMost(Duration.ofSeconds(20)).until(() -> effects("p:") == 60);
        await().pollDelay(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() -> true);
        String checkpointA = resumeId(ref);
        assertThat(checkpointA).isNotNull();
        int afterCheckpoint = ids.size() - 1 - ids.indexOf(checkpointA);
        assertThat(afterCheckpoint).as("entries applied by A after its last checkpoint").isPositive();

        long tokenB = takeOver("b", ref);
        await().atMost(Duration.ofSeconds(10)).until(a::finished);
        assertThat(resumeId(ref)).isEqualTo(checkpointA);
        start("b", ref, tokenB);
        String last = null;
        for (int i = 0; i < 30; i++) {
            last = add(key, devices.get(i % 3));
        }
        awaitResume(ref, last);

        // B 从 A 的存档重放：A 存档之后的条目再次应用，其副作用按重复键视为已做过
        assertThat(counter("conduit.rules.runtime.effects", "result", "duplicate")).isPositive()
                .isLessThanOrEqualTo(afterCheckpoint);
        assertThat(counter("conduit.rules.runtime.effects", "result", "applied")).isEqualTo(90.0);
        assertThat(total()).isEqualTo(90);
        assertThat(counts().values()).containsOnly(30);
        assertThat(effects("p:")).isEqualTo(90);
    }

    /** 数据转发（V0.7-B）：待发批次与存档同事务，中途换主后每条恰好转发一次。 */
    @Test
    void forwardsEachMessageExactlyOnceAcrossTakeover() {
        layout = new BusLayout(1, 1, null, null, 0L);
        tap = new dev.conduit.server.forward.ForwardTap(new dev.conduit.server.forward.ForwardFilters(forwardMapper),
                deviceScopes, objectMapper);
        long forward = jdbc.queryForObject("""
                insert into data_forward (tenant_id, name, type, url, secret_enc, created_by_name, updated_by_name)
                values (?, '转发', 'HTTP', 'https://example.com', 'x', 't', 't') returning id
                """, Long.class, tenant);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        start("a", ref, claim("a", ref), dbLeases("a"), Duration.ofHours(1), 32);
        // 先满 32 条让它存档一次，再写不足 32 条的一段：这一段已处理、未存档，换主后由 B 重放
        for (int i = 0; i < 40; i++) {
            add(key, d);
        }
        await().atMost(Duration.ofSeconds(20)).until(() -> effects("p:") == 40 && forwarded(forward).size() >= 32);
        for (int i = 0; i < 20; i++) {
            add(key, d);
        }
        await().atMost(Duration.ofSeconds(20)).until(() -> effects("p:") == 60);
        int before = forwarded(forward).size();
        assertThat(before).as("只有存过档的才落库").isLessThan(60);

        long tokenB = takeOver("b", ref);
        start("b", ref, tokenB);
        String last = null;
        for (int i = 0; i < 20; i++) {
            last = add(key, d);
        }
        awaitResume(ref, last);
        List<Long> all = forwarded(forward);
        assertThat(all).hasSize(80).doesNotHaveDuplicates();
        assertThat(jdbc.queryForObject("select sum(records) from data_forward_batch where forward_id = ?", Integer.class,
                forward)).isEqualTo(80);

        // 转发停用后照常存档，不再写入
        jdbc.update("update data_forward set enabled = false where id = ?", forward);
        awaitResume(ref, add(key, d));
        assertThat(forwarded(forward)).hasSize(80);
    }

    /** 已落库的数据的 ts。 */
    private List<Long> forwarded(long forward) {
        List<Long> out = new ArrayList<>();
        jdbc.query("select body from data_forward_batch where forward_id = ? order by id", rs -> {
            for (String r : dev.conduit.server.forward.ForwardBody.unpack(rs.getBytes(1))) {
                out.add(((Number) com.jayway.jsonpath.JsonPath.read(r, "$.ts")).longValue());
            }
        }, forward);
        return out;
    }

    @Test
    void failedSideEffectReplaysEntryInsteadOfSkipping() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        // 第一次副作用事务失败（数据库不可用）：不能把这条当作已处理
        counter.failEffects.set(1);
        long ts = tsBase + 5000;
        String id = add(key, d.productKey(), d.deviceKey(), ts, null);

        start("a", ref, claim("a", ref));
        await().atMost(Duration.ofSeconds(20)).until(() -> id.equals(resumeId(ref)));

        assertThat(effects("p:" + d.deviceKey() + ":" + ts)).isEqualTo(1);
        assertThat(counter("conduit.rules.runtime.skipped", "reason", "PROCESSOR_ERROR")).isZero();
        assertThat(counts()).containsEntry(d.deviceKey(), 1);
    }

    @Test
    void wrappedSideEffectFailureReplaysEntryInsteadOfSkipping() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        // 处理器捕获副作用失败、包装成 IllegalStateException 再抛：仍须重放，不能算处理器缺陷
        counter.wrapEffectFailures = true;
        counter.failEffects.set(1);
        long ts = tsBase + 6000;
        String id = add(key, d.productKey(), d.deviceKey(), ts, null);

        start("a", ref, claim("a", ref));
        await().atMost(Duration.ofSeconds(20)).until(() -> id.equals(resumeId(ref)));

        assertThat(effects("p:" + d.deviceKey() + ":" + ts)).isEqualTo(1);
        assertThat(counter("conduit.rules.runtime.skipped", "reason", "PROCESSOR_ERROR")).isZero();
        assertThat(counts()).containsEntry(d.deviceKey(), 1);
    }

    @Test
    void wrappedSideEffectFailureInTimerReplaysTimer() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        counter.wrapEffectFailures = true;
        counter.failTimerEffects.set(1);
        long ts = System.currentTimeMillis() - 5000;
        add(key, d.productKey(), d.deviceKey(), ts, "\"timerDelay\":9");

        start("a", ref, claim("a", ref));
        // 第一次定时器副作用失败 → 从存档重放（定时器随之恢复）→ 再次触发成功
        await().atMost(Duration.ofSeconds(20)).until(() -> effects("t:" + d.deviceKey() + ":" + (ts + 9)) == 1);
        String last = add(key, d);
        awaitResume(ref, last);
        assertThat(counter("conduit.rules.runtime.skipped", "reason", "PROCESSOR_ERROR")).isZero();
        assertThat(counter.failTimerEffects.get()).isZero();
        assertThat(counts()).containsEntry(d.deviceKey(), 2);
    }

    @Test
    void timerErrorIsSkippedAndStreamContinues() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        long ts = System.currentTimeMillis() - 5000;
        counter.boomTimers.add(ts + 7);
        add(key, d.productKey(), d.deviceKey(), ts, "\"timerDelay\":7");

        start("a", ref, claim("a", ref));
        await().atMost(Duration.ofSeconds(10))
                .until(() -> counter("conduit.rules.runtime.skipped", "reason", "PROCESSOR_ERROR") == 1.0);
        String last = add(key, d);
        awaitResume(ref, last);
        // 出错的定时器不会每轮再触发，后续消息照常处理
        await().pollDelay(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() -> true);
        assertThat(counter("conduit.rules.runtime.skipped", "reason", "PROCESSOR_ERROR")).isEqualTo(1.0);
        assertThat(counts()).containsEntry(d.deviceKey(), 2);
        assertThat(effects("t:")).isZero();
    }

    @Test
    void staleHolderEffectRejectedByFence() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        // 存档间隔很长：只有副作用路径会碰到栅栏
        StreamWorker a = start("a", ref, claim("a", ref), blindLeases(), Duration.ofHours(1));
        takeOver("b", ref);

        add(key, d);

        await().atMost(Duration.ofSeconds(10)).until(a::finished);
        assertThat(effects("")).isZero();
        assertThat(resumeId(ref)).isNull();
    }

    @Test
    void truncatedStreamRecordsGap() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(add(key, d));
        }
        // 上一持有者存档在第 2 条；之后第 3 条在被读之前就被裁掉
        jdbc.update("insert into rule_stream_checkpoint (epoch, stream_index, resume_id, handed_over, updated_at) "
                + "values (1, 0, ?, false, now())", ids.get(1));
        redis.opsForStream().trim(key, 2, false);

        start("a", ref, claim("a", ref));
        awaitResume(ref, ids.get(4));

        assertThat(counter("conduit.rules.runtime.gap", "stream", key)).isEqualTo(1.0);
        assertThat(total()).isEqualTo(2);
    }

    @Test
    void timersFireOnlyAfterCatchingUpToTail() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        // 先写满 2.5 个批次（batch = 4，共 10 条），第 1 条登记一个早已到期的定时器
        add(key, d.productKey(), d.deviceKey(), tsBase, "\"timerDelay\":1000");
        String last = null;
        for (int i = 1; i < 10; i++) {
            last = add(key, d);
        }
        start("a", ref, claim("a", ref), dbLeases("a"), Duration.ofMillis(200), 50_000, 4);
        awaitResume(ref, last);
        await().atMost(Duration.ofSeconds(10)).until(() -> !counter.timerSeenAt.isEmpty());
        // 前两批（各 4 条）处理期间定时器不触发；读到不足一批（2 条）的那一轮之后才触发，此时 10 条都已处理
        assertThat(counter.timerSeenAt).containsExactly(10);
    }

    @Test
    void timerSurvivesTakeover() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        StreamWorker a = start("a", ref, claim("a", ref));

        long ts = System.currentTimeMillis();
        String id = add(key, d.productKey(), d.deviceKey(), ts, "\"timerDelay\":4000");
        awaitResume(ref, id);
        // 存档里已有定时器；在它到期之前换主
        long tokenB = takeOver("b", ref);
        await().atMost(Duration.ofSeconds(10)).until(a::finished);
        assertThat(effects("t:")).isZero();
        start("b", ref, tokenB);

        await().atMost(Duration.ofSeconds(20)).until(() -> effects("t:") == 1);
        assertThat(jdbc.queryForObject("select effect_key from rule_runtime_probe_effect where effect_key like 't:%'",
                String.class)).isEqualTo("t:" + d.deviceKey() + ":" + (ts + 4000));
    }

    @Test
    void oldStreamHandsOverAfterSealAndTail() {
        layout = new BusLayout(2, 2, 1L, 1, 0L);
        StreamRef old = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d1 = device(0, 2);
        TestDevice d2 = device(1, 2);
        String last = null;
        for (int i = 0; i < 10; i++) {
            last = add(key, i % 2 == 0 ? d1 : d2);
        }
        StreamWorker w = start("a", old, claim("a", old));
        awaitResume(old, last);
        assertThat(handedOver(old)).isFalse();
        assertThat(w.finished()).isFalse();

        sealed.add(1L);

        await().atMost(Duration.ofSeconds(10)).until(() -> handedOver(old) && w.finished());
        assertThat(resumeId(old)).isEqualTo(last);
        assertThat(jdbc.queryForObject("select count(*) from rule_slot_state where epoch = 2 and applied_id = '0-0'",
                Integer.class)).isEqualTo(BusSlots.SLOTS);
        assertThat(jdbc.queryForObject("select owner from rule_stream_lease where epoch = 1 and stream_index = 0",
                String.class)).isNull();
        assertThat(counts()).containsEntry(d1.deviceKey(), 5).containsEntry(d2.deviceKey(), 5);
    }

    @Test
    void newStreamWaitsForHandoverThenReadsFromStart() {
        layout = new BusLayout(2, 2, 1L, 1, 0L);
        StreamRef old = new StreamRef(1, 0);
        StreamRef current = new StreamRef(2, 0);
        String oldKey = BusLayout.key(1, 0);
        String newKey = BusLayout.key(2, 0);
        TestDevice even = device(0, 2);
        TestDevice odd = device(1, 2);
        for (int i = 0; i < 5; i++) {
            add(oldKey, even);
            add(oldKey, odd);
        }
        String last = null;
        for (int i = 0; i < 4; i++) {
            last = add(newKey, even);
        }

        start("b", current, claim("b", current));
        await().atMost(Duration.ofSeconds(10)).until(() -> gauge("conduit.rules.runtime.handoff.waiting") == 1.0);
        // 等待期间不读新流、不存档
        await().pollDelay(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() -> true);
        assertThat(resumeId(current)).isNull();

        sealed.add(1L);
        start("a", old, claim("a", old));

        awaitResume(current, last);
        assertThat(handedOver(old)).isTrue();
        assertThat(gauge("conduit.rules.runtime.handoff.waiting")).isZero();
        assertThat(counts()).containsEntry(even.deviceKey(), 9).containsEntry(odd.deviceKey(), 5);
    }

    @Test
    void oldStreamWithoutCheckpointIsReadThenHandedOver() {
        layout = new BusLayout(2, 2, 1L, 1, 0L);
        sealed.add(1L);
        StreamRef old = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 2);
        String last = null;
        for (int i = 0; i < 6; i++) {
            last = add(key, d);
        }

        StreamWorker w = start("a", old, claim("a", old));

        await().atMost(Duration.ofSeconds(10)).until(() -> handedOver(old) && w.finished());
        assertThat(resumeId(old)).isEqualTo(last);
        assertThat(counts()).containsEntry(d.deviceKey(), 6);
    }

    @Test
    void unknownDeviceIsSkippedAndCounted() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        add(key, d);
        add(key, d.productKey(), unique("ghost"), null, null);
        String last = add(key, d);

        start("a", ref, claim("a", ref));
        awaitResume(ref, last);

        assertThat(counter("conduit.rules.runtime.skipped", "reason", "UNKNOWN_DEVICE")).isEqualTo(1.0);
        assertThat(counts()).containsEntry(d.deviceKey(), 2);
    }

    @Test
    void processorErrorSkipsEntryWithoutStallingStream() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        add(key, d);
        add(key, d.productKey(), d.deviceKey(), null, "\"boom\":1");
        String last = add(key, d);

        start("a", ref, claim("a", ref));
        awaitResume(ref, last);

        assertThat(counter("conduit.rules.runtime.skipped", "reason", "PROCESSOR_ERROR")).isEqualTo(1.0);
        assertThat(counts()).containsEntry(d.deviceKey(), 2);
    }

    @Test
    void gracefulStopWritesFinalCheckpoint() {
        layout = new BusLayout(1, 1, null, null, 0L);
        StreamRef ref = new StreamRef(1, 0);
        String key = BusLayout.key(1, 0);
        TestDevice d = device(0, 1);
        StreamWorker w = start("a", ref, claim("a", ref), dbLeases("a"), Duration.ofHours(1));
        String last = null;
        for (int i = 0; i < 3; i++) {
            last = add(key, d);
        }
        await().pollDelay(Duration.ofMillis(500)).atMost(Duration.ofSeconds(2)).until(() -> true);

        w.requestStop(false);

        await().atMost(Duration.ofSeconds(10)).until(w::finished);
        assertThat(resumeId(ref)).isEqualTo(last);
        assertThat(counts()).containsEntry(d.deviceKey(), 3);
    }

    private double gauge(String name) {
        Gauge g = meters.find(name).gauge();
        return g == null ? Double.NaN : g.value();
    }
}
