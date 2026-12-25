package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusSlots;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 规则运行时的存档读写（spec 6.3、6.5），表 {@code rule_slot_state} 与 {@code rule_stream_checkpoint}（平台级表）。
 *
 * <p>写入一律在一个事务里按固定顺序：先 {@link StreamLeaseMapper#lockAndCheck} 锁本流租约行并校验 owner 与租约号
 * （栅栏，不符则回滚返回 false）→ upsert 槽状态 → upsert 流存档。槽状态的 upsert 带条件
 * {@code rule_slot_state.epoch <= 本流 epoch}：槽已被更新 epoch 的流接管后，旧 epoch 的写入一律不生效。
 * 流存档已标记交接（{@code handed_over}）后不再改写。
 *
 * <p>一条流（epoch，序号 i，该 epoch 的流数 S）的槽 = {@code slot mod S == i} 的全部槽（共 1024 / S 个）。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class CheckpointStore {

    private static final Consumer<JdbcTemplate> NOTHING = jdbc -> {
    };

    private static final String UPSERT_SLOT = """
            insert into rule_slot_state (slot, epoch, applied_id, state, updated_at)
            values (?, ?, ?, ?, now())
            on conflict (slot) do update
               set epoch = excluded.epoch, applied_id = excluded.applied_id, state = excluded.state,
                   updated_at = excluded.updated_at
             where rule_slot_state.epoch <= ?
            """;

    private static final String UPSERT_CHECKPOINT = """
            insert into rule_stream_checkpoint
                (epoch, stream_index, resume_id, handed_over, lag_ms, window_ms, state_bytes, updated_at)
            values (?, ?, ?, ?, ?, ?, ?, now())
            on conflict (epoch, stream_index) do update
               set resume_id = excluded.resume_id, handed_over = excluded.handed_over, lag_ms = excluded.lag_ms,
                   window_ms = excluded.window_ms, state_bytes = excluded.state_bytes,
                   updated_at = excluded.updated_at
             where not rule_stream_checkpoint.handed_over
            """;

    /**
     * 存档时一并写入的流计量。
     *
     * @param lagMs      积压（毫秒）
     * @param windowMs   保留窗口（毫秒）
     * @param stateBytes 本流状态字节数；在本次编码之后求值，因此包含本次写入的槽的新大小
     */
    public record Metrics(long lagMs, long windowMs, LongSupplier stateBytes) {
    }

    /**
     * 加载结果。
     *
     * @param resumeId   存档的恢复位置；没有存档为 null（从流首读）
     * @param handedOver 本流是否已交接给新 epoch（是则不应再处理）
     * @param slots      本流全部槽的状态（槽号 → 状态），没有行的槽为空状态
     */
    public record Loaded(String resumeId, boolean handedOver, Map<Integer, SlotState> slots) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final StreamLeaseMapper leases;
    private final ProcessorRegistry registry;
    private final String owner;

    /** Spring 装配：owner 取本实例的租约 owner（分配器的 instance id）。 */
    @Autowired
    public CheckpointStore(JdbcTemplate jdbc, PlatformTransactionManager txManager, StreamLeaseMapper leases,
                           ProcessorRegistry registry, StreamAllocator allocator) {
        this(jdbc, txManager, leases, registry, allocator.instanceId());
    }

    /** 测试装配：owner 直接给出。 */
    CheckpointStore(JdbcTemplate jdbc, PlatformTransactionManager txManager, StreamLeaseMapper leases,
                    ProcessorRegistry registry, String owner) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.leases = leases;
        this.registry = registry;
        this.owner = owner;
    }

    /** 租约 owner（本实例 id）。 */
    public String owner() {
        return owner;
    }

    /** 为一条持有的流创建带栅栏的副作用工厂。 */
    public FencedEffects effects(StreamRef ref, long token, RuleRuntimeMetrics metrics) {
        return new FencedEffects(tx, leases, owner, ref, token, metrics);
    }

    /** 流（序号 index，流数 streams）包含的槽号，升序。 */
    static List<Integer> slotsOf(int index, int streams) {
        List<Integer> out = new ArrayList<>(BusSlots.SLOTS / streams);
        for (int s = index; s < BusSlots.SLOTS; s += streams) {
            out.add(s);
        }
        return out;
    }

    /**
     * 存档（spec 6.3 三步，一个事务）。
     *
     * @param resumeId 恢复位置 = 本流全部槽已应用位置的最小值
     * @param dirty    自上次存档以来有变化的槽；已应用位置为 null 的按 resumeId 写
     * @return false 表示栅栏不符（已失去租约），事务已回滚、什么都没写
     */
    public boolean save(StreamRef ref, long token, String resumeId, Collection<SlotState> dirty, Metrics m) {
        return save(ref, token, resumeId, dirty, m, NOTHING);
    }

    /** 同上，另在同一事务里执行旁路攒下的写入（见 {@link CheckpointTap}）。 */
    public boolean save(StreamRef ref, long token, String resumeId, Collection<SlotState> dirty, Metrics m,
                        Consumer<JdbcTemplate> extra) {
        List<Object[]> rows = encode(dirty, ref.epoch(), null, resumeId, ref.epoch());
        long stateBytes = m.stateBytes().getAsLong();
        Boolean ok = tx.execute(status -> {
            if (!leases.lockAndCheck(ref.epoch(), ref.index(), owner, token)) {
                status.setRollbackOnly();
                return false;
            }
            if (!rows.isEmpty()) {
                jdbc.batchUpdate(UPSERT_SLOT, rows);
            }
            jdbc.update(UPSERT_CHECKPOINT, ref.epoch(), ref.index(), resumeId, false, m.lagMs(), m.windowMs(),
                    stateBytes);
            extra.accept(jdbc);
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    /**
     * 交接（spec 6.5 第 2 步，一个事务）：栅栏 → 本流每个槽写为 {@code epoch = newEpoch}、{@code applied_id = '0-0'}
     * （空槽也写，新流据此判断全部槽已就绪）→ 本流存档 {@code handed_over = true}、恢复位置为读到的流尾
     * （布局服务据此统计封口后的迟到条目）→ 释放本流租约。调用方随后通知分配器（{@link StreamAllocator#release}）。
     *
     * @param resumeId          已读到的位置（流尾）
     * @param allSlotsOfStream  本流全部槽的状态；写入前各槽的已应用位置被置为 {@code 0-0}
     * @return false 表示栅栏不符，事务已回滚
     */
    public boolean handOver(StreamRef ref, long token, String resumeId, Collection<SlotState> allSlotsOfStream,
                            long newEpoch) {
        return handOver(ref, token, resumeId, allSlotsOfStream, newEpoch, NOTHING);
    }

    /** 同上，另在同一事务里执行旁路攒下的写入（见 {@link CheckpointTap}）。 */
    public boolean handOver(StreamRef ref, long token, String resumeId, Collection<SlotState> allSlotsOfStream,
                            long newEpoch, Consumer<JdbcTemplate> extra) {
        long[] total = {0};
        List<Object[]> rows = encode(allSlotsOfStream, newEpoch, StreamIds.ZERO, StreamIds.ZERO, ref.epoch());
        allSlotsOfStream.forEach(s -> total[0] += s.encodedSize());
        Boolean ok = tx.execute(status -> {
            if (!leases.lockAndCheck(ref.epoch(), ref.index(), owner, token)) {
                status.setRollbackOnly();
                return false;
            }
            jdbc.batchUpdate(UPSERT_SLOT, rows);
            jdbc.update(UPSERT_CHECKPOINT, ref.epoch(), ref.index(), resumeId, true, 0L, null, total[0]);
            extra.accept(jdbc);
            leases.release(ref.epoch(), ref.index(), owner, token);
            return true;
        });
        return Boolean.TRUE.equals(ok);
    }

    /**
     * 编码槽为 upsert 参数行：{@code [slot, writeEpoch, applied_id, state, guardEpoch]}。
     *
     * @param forceApplied 非 null 时所有槽都写该位置（并同步到内存状态）；否则写各槽自己的位置，null 的用 fallback
     */
    private List<Object[]> encode(Collection<SlotState> slots, long writeEpoch, String forceApplied, String fallback,
                                  long guardEpoch) {
        List<Object[]> rows = new ArrayList<>(slots.size());
        for (SlotState s : slots) {
            if (forceApplied != null) {
                s.appliedId(forceApplied);
            }
            byte[] bytes = SlotStateCodec.encode(s, registry);
            s.encodedSize(bytes.length);
            String applied = s.appliedId() == null ? fallback : s.appliedId();
            rows.add(new Object[]{s.slot(), writeEpoch, applied, bytes, guardEpoch});
        }
        return rows;
    }

    /**
     * 加载一条流的存档与全部槽状态。槽的已应用位置以列 {@code applied_id} 为准：
     * 行的 epoch 等于本流时取该列；早于本流（上一布局遗留、未经交接）时视为 {@code 0-0}（本流从头应用，状态保留）；
     * 晚于本流（已被新 epoch 接管）时按空状态处理（写回会被 epoch 条件拒绝）。
     *
     * @param streams 本流所在 epoch 的流数 S
     */
    public Loaded load(StreamRef ref, int streams) {
        List<Map<String, Object>> cp = jdbc.queryForList(
                "select resume_id, handed_over from rule_stream_checkpoint where epoch = ? and stream_index = ?",
                ref.epoch(), ref.index());
        String resumeId = cp.isEmpty() ? null : (String) cp.get(0).get("resume_id");
        boolean handedOver = !cp.isEmpty() && Boolean.TRUE.equals(cp.get(0).get("handed_over"));
        Map<Integer, SlotState> slots = new LinkedHashMap<>();
        for (int slot : slotsOf(ref.index(), streams)) {
            slots.put(slot, new SlotState(slot));
        }
        jdbc.query("select slot, epoch, applied_id, state from rule_slot_state where slot % ? = ?", rs -> {
            int slot = rs.getInt("slot");
            long epoch = rs.getLong("epoch");
            if (epoch > ref.epoch() || !slots.containsKey(slot)) {
                return;
            }
            byte[] bytes = rs.getBytes("state");
            SlotState s = SlotStateCodec.decode(slot, bytes, registry);
            s.appliedId(epoch == ref.epoch() ? rs.getString("applied_id") : StreamIds.ZERO);
            s.encodedSize(bytes.length);
            if (s.droppedOnDecode() == 0) {
                s.markClean();
            }
            slots.put(slot, s);
        }, streams, ref.index());
        return new Loaded(resumeId, handedOver, slots);
    }

    /**
     * 新 epoch 的流（序号 index，流数 streams）的全部槽是否都已交接到该 epoch：每个槽都有行且 {@code epoch >= epoch}。
     */
    public boolean slotsReady(long epoch, int index, int streams) {
        Integer ready = jdbc.queryForObject(
                "select count(*) from rule_slot_state where slot % ? = ? and epoch >= ?", Integer.class,
                streams, index, epoch);
        return ready != null && ready >= BusSlots.SLOTS / streams;
    }
}
