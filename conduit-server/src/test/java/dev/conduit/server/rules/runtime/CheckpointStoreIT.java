package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusSlots;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 存档读写的集成测试（spec 6.3、6.5）：租约栅栏、旧 epoch 不能覆盖新 epoch 的槽、交接写全部槽并释放租约、新流就绪判断。
 */
class CheckpointStoreIT extends IntegrationTestBase {

    @Autowired
    PlatformTransactionManager txManager;
    @Autowired
    StreamLeaseMapper leases;

    ProcessorRegistry registry;
    io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    @BeforeEach
    void setUp() {
        clean();
        registry = new ProcessorRegistry(List.of(new CountingProcessor(jdbc, true)));
    }

    @AfterEach
    void clean() {
        jdbc.update("delete from rule_stream_lease");
        jdbc.update("delete from rule_stream_checkpoint");
        jdbc.update("delete from rule_slot_state");
        jdbc.update("delete from rule_runtime_probe_effect");
    }

    private CheckpointStore store(String owner) {
        return new CheckpointStore(jdbc, txManager, leases, registry, owner);
    }

    /** 让租约立即过期，使他人可以认领。 */
    private void expire(StreamRef ref) {
        jdbc.update("update rule_stream_lease set lease_until = now() - interval '1 second' "
                + "where epoch = ? and stream_index = ?", ref.epoch(), ref.index());
    }

    /** 一个带状态（设备 d 的一个 ts）的槽。 */
    private SlotState slotWith(int slot, String deviceKey, long ts, String applied) {
        SlotState s = new SlotState(slot);
        s.putEntry(deviceKey, CountingProcessor.ID, "c", new SlotState.Entry(new TreeSet<>(List.of(ts)), 0));
        s.appliedId(applied);
        s.markDirty();
        return s;
    }

    private static CheckpointStore.Metrics metrics() {
        return new CheckpointStore.Metrics(0, 0, () -> 0L);
    }

    private Map<String, Object> slotRow(int slot) {
        return jdbc.queryForMap("select epoch, applied_id from rule_slot_state where slot = ?", slot);
    }

    @Test
    void staleTokenCannotCheckpoint() {
        StreamRef ref = new StreamRef(1, 0);
        long tokenA = leases.claim(1, 0, "a", 30);
        expire(ref);
        long tokenB = leases.claim(1, 0, "b", 30);
        assertThat(tokenB).isGreaterThan(tokenA);

        boolean stale = store("a").save(ref, tokenA, "5-0", List.of(slotWith(0, "d", 1, "5-0")), metrics());
        assertThat(stale).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from rule_slot_state", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from rule_stream_checkpoint", Integer.class)).isZero();

        boolean current = store("b").save(ref, tokenB, "6-0", List.of(slotWith(0, "d", 1, "6-0")),
                new CheckpointStore.Metrics(12, 345, () -> 77L));
        assertThat(current).isTrue();
        assertThat(slotRow(0)).containsEntry("applied_id", "6-0");
        Map<String, Object> cp = jdbc.queryForMap("select resume_id, handed_over, lag_ms, window_ms, state_bytes "
                + "from rule_stream_checkpoint where epoch = 1 and stream_index = 0");
        assertThat(cp).containsEntry("resume_id", "6-0").containsEntry("handed_over", false)
                .containsEntry("lag_ms", 12L).containsEntry("window_ms", 345L).containsEntry("state_bytes", 77L);
    }

    @Test
    void staleTokenSideEffectIsRejected() {
        StreamRef ref = new StreamRef(1, 0);
        long tokenA = leases.claim(1, 0, "a", 30);
        expire(ref);
        leases.claim(1, 0, "b", 30);
        FencedEffects fx = store("a").effects(ref, tokenA, new RuleRuntimeMetrics(meters));
        Effects e = fx.create(new SlotState(0), "d", CountingProcessor.ID);
        assertThatThrownBy(() -> e.sideEffect("k", () -> jdbc.update(
                "insert into rule_runtime_probe_effect (effect_key, device_key) values ('k', 'd')")))
                .isInstanceOf(LeaseLostException.class);
        assertThat(jdbc.queryForObject("select count(*) from rule_runtime_probe_effect", Integer.class)).isZero();
    }

    @Test
    void duplicateEffectKeyIsTreatedAsAlreadyDone() {
        StreamRef ref = new StreamRef(1, 0);
        long token = leases.claim(1, 0, "a", 30);
        Effects e = store("a").effects(ref, token, new RuleRuntimeMetrics(meters))
                .create(new SlotState(0), "d", CountingProcessor.ID);
        // 普通 INSERT（无 on conflict）+ 同事务的第二步写入：重放时整个动作视为已做过
        SideEffect action = () -> {
            jdbc.update("insert into rule_runtime_probe_effect (effect_key, device_key) values ('k1', 'd')");
            jdbc.update("insert into rule_runtime_probe_effect (effect_key, device_key) values ('k1-extra', 'd')");
        };
        e.sideEffect("k1", action);
        e.sideEffect("k1", action);

        assertThat(jdbc.queryForObject("select count(*) from rule_runtime_probe_effect", Integer.class)).isEqualTo(2);
        assertThat(meters.get("conduit.rules.runtime.effects").tag("result", "applied").counter().count())
                .isEqualTo(1.0);
        assertThat(meters.get("conduit.rules.runtime.effects").tag("result", "duplicate").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void wrappedDuplicateKeyIsTreatedAsAlreadyDone() {
        StreamRef ref = new StreamRef(1, 0);
        long token = leases.claim(1, 0, "a", 30);
        Effects e = store("a").effects(ref, token, new RuleRuntimeMetrics(meters))
                .create(new SlotState(0), "d", CountingProcessor.ID);
        SideEffect action = () -> {
            try {
                jdbc.update("insert into rule_runtime_probe_effect (effect_key, device_key) values ('k3', 'd')");
            } catch (RuntimeException ex) {
                throw new IllegalStateException("wrapped", ex);
            }
        };
        e.sideEffect("k3", action);
        e.sideEffect("k3", action);

        assertThat(jdbc.queryForObject("select count(*) from rule_runtime_probe_effect", Integer.class)).isEqualTo(1);
        assertThat(meters.get("conduit.rules.runtime.effects").tag("result", "duplicate").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    void failedSideEffectTransactionIsReportedNotSwallowed() {
        StreamRef ref = new StreamRef(1, 0);
        long token = leases.claim(1, 0, "a", 30);
        Effects e = store("a").effects(ref, token, new RuleRuntimeMetrics(meters))
                .create(new SlotState(0), "d", CountingProcessor.ID);
        assertThatThrownBy(() -> e.sideEffect("k2", () -> {
            jdbc.update("insert into rule_runtime_probe_effect (effect_key, device_key) values ('k2', 'd')");
            throw new org.springframework.transaction.CannotCreateTransactionException("db down");
        })).isInstanceOf(SideEffectFailedException.class);
        assertThat(jdbc.queryForObject("select count(*) from rule_runtime_probe_effect", Integer.class)).isZero();
    }

    @Test
    void olderEpochCannotOverwriteSlot() {
        // 槽 0 已被 epoch 2 接管
        jdbc.update("insert into rule_slot_state (slot, epoch, applied_id, state, updated_at) "
                + "values (0, 2, '9-0', ?, now())", (Object) SlotStateCodec.encode(new SlotState(0), registry));
        StreamRef old = new StreamRef(1, 0);
        long token = leases.claim(1, 0, "a", 30);

        boolean ok = store("a").save(old, token, "5-0",
                List.of(slotWith(0, "d", 1, "5-0"), slotWith(2, "d2", 1, "5-0")), metrics());

        assertThat(ok).isTrue();
        assertThat(slotRow(0)).containsEntry("epoch", 2L).containsEntry("applied_id", "9-0");
        assertThat(slotRow(2)).containsEntry("epoch", 1L).containsEntry("applied_id", "5-0");
    }

    @Test
    void handOverMarksAllSlotsAndReleases() {
        // 布局 epoch 1、S = 2：流 1 包含全部奇数槽（512 个）
        StreamRef ref = new StreamRef(1, 1);
        long token = leases.claim(1, 1, "a", 30);
        CheckpointStore s = store("a");
        CheckpointStore.Loaded loaded = s.load(ref, 2);
        assertThat(loaded.resumeId()).isNull();
        assertThat(loaded.handedOver()).isFalse();
        assertThat(loaded.slots()).hasSize(BusSlots.SLOTS / 2).allSatisfy((slot, st) -> assertThat(slot % 2).isOne());
        loaded.slots().put(1, slotWith(1, "d", 42, "7-0"));

        boolean ok = s.handOver(ref, token, "8-0", loaded.slots().values(), 2);

        assertThat(ok).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from rule_slot_state where epoch = 2 and applied_id = '0-0' "
                + "and slot % 2 = 1", Integer.class)).isEqualTo(BusSlots.SLOTS / 2);
        assertThat(jdbc.queryForObject("select count(*) from rule_slot_state where slot % 2 = 0", Integer.class)).isZero();
        assertThat(jdbc.queryForMap("select resume_id, handed_over from rule_stream_checkpoint "
                + "where epoch = 1 and stream_index = 1"))
                .containsEntry("resume_id", "8-0").containsEntry("handed_over", true);
        assertThat(jdbc.queryForMap("select owner, lease_until from rule_stream_lease where epoch = 1 and stream_index = 1"))
                .containsEntry("owner", null).containsEntry("lease_until", null);
        // 新 epoch 的流从 0-0 开始，状态随槽带过去
        CheckpointStore.Loaded next = s.load(new StreamRef(2, 1), 4);
        assertThat(next.slots()).hasSize(BusSlots.SLOTS / 4);
        SlotState carried = next.slots().get(1);
        assertThat(carried.appliedId()).isEqualTo("0-0");
        assertThat(carried.entry("d", CountingProcessor.ID, "c").state()).isEqualTo(new TreeSet<>(List.of(42L)));
        // 已交接的流再次加载能看到交接标志；交接后不能再改写存档
        assertThat(s.load(ref, 2).handedOver()).isTrue();
        assertThat(s.handOver(ref, token, "9-0", loaded.slots().values(), 2)).isFalse();
    }

    @Test
    void slotsReadyRequiresAllSlotsAtNewEpoch() {
        // epoch 2、S = 2 的流 0：偶数槽 512 个
        assertThat(store("a").slotsReady(2, 0, 2)).isFalse();
        byte[] empty = SlotStateCodec.encode(new SlotState(0), registry);
        for (int slot = 2; slot < BusSlots.SLOTS; slot += 2) {
            jdbc.update("insert into rule_slot_state (slot, epoch, applied_id, state, updated_at) "
                    + "values (?, 2, '0-0', ?, now())", slot, empty);
        }
        assertThat(store("a").slotsReady(2, 0, 2)).isFalse();
        jdbc.update("insert into rule_slot_state (slot, epoch, applied_id, state, updated_at) "
                + "values (0, 1, '5-0', ?, now())", (Object) empty);
        assertThat(store("a").slotsReady(2, 0, 2)).as("one slot still at the old epoch").isFalse();
        jdbc.update("update rule_slot_state set epoch = 2 where slot = 0");
        assertThat(store("a").slotsReady(2, 0, 2)).isTrue();
        // 奇数流不受影响
        assertThat(store("a").slotsReady(2, 1, 2)).isFalse();
    }
}
