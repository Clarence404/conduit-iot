package dev.conduit.server.rules.runtime;

import dev.conduit.common.message.MessageType;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 集成测试用的计数处理器：按设备记录已见过的属性消息 ts 集合（按（设备，ts）去重），实例键固定 {@code c}。
 * <ul>
 *   <li>属性里带 {@code timerDelay} 时登记定时器 {@code fireAt = ts + timerDelay}，到期发副作用 {@code t:<设备>:<fireAt>}；</li>
 *   <li>{@code effects} 为真时每个新 ts 发副作用 {@code p:<设备>:<ts>}；</li>
 *   <li>属性里带 {@code boom} 时抛异常（模拟处理器缺陷）；{@link #boomTimers} 中的 fireAt 在 onTimer 里抛异常；</li>
 *   <li>{@link #failEffects} / {@link #failTimerEffects} 大于 0 时消息 / 定时器的副作用动作抛
 *       {@code CannotCreateTransactionException}（模拟数据库不可用）并减一；</li>
 *   <li>{@link #wrapEffectFailures} 为真时处理器捕获副作用异常、包装为 {@code IllegalStateException} 再抛出。</li>
 * </ul>
 * 副作用以普通 INSERT 写 {@code rule_runtime_probe_effect}（effect_key 主键，不带 on conflict）：重放撞唯一约束
 * 由运行时视为已做过，用来验证栅栏与「效果恰好一次」。
 */
final class CountingProcessor implements KeyedProcessor<TreeSet<Long>> {

    static final String ID = "test.counter";

    private final JdbcTemplate jdbc;
    private final boolean effects;
    /** onTimer 时抛异常的 fireAt。 */
    final Set<Long> boomTimers = ConcurrentHashMap.newKeySet();
    /** 还要失败的副作用次数。 */
    final AtomicInteger failEffects = new AtomicInteger();
    /** 定时器还要失败的副作用次数。 */
    final AtomicInteger failTimerEffects = new AtomicInteger();
    /** 已处理的属性消息回调次数。 */
    final AtomicInteger messagesSeen = new AtomicInteger();
    /** 每次定时器回调时，已处理的属性消息回调次数（证明定时器在追上流尾之后才触发）。 */
    final java.util.List<Integer> timerSeenAt = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** 处理器是否捕获并包装副作用异常。 */
    volatile boolean wrapEffectFailures;

    CountingProcessor(JdbcTemplate jdbc, boolean effects) {
        this.jdbc = jdbc;
        this.effects = effects;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public Set<String> instanceKeys(DeviceEvent e) {
        return Set.of("c");
    }

    @Override
    public TreeSet<Long> onMessage(DeviceEvent e, String instanceKey, TreeSet<Long> state, Effects fx) {
        TreeSet<Long> s = state == null ? new TreeSet<>() : state;
        if (e.type() != MessageType.PROPERTY) {
            return s;
        }
        if (e.properties().containsKey("boom")) {
            throw new IllegalStateException("test processor failure");
        }
        messagesSeen.incrementAndGet();
        boolean fresh = s.add(e.ts());
        if (fresh && effects) {
            insert(fx, "p:" + e.deviceKey() + ":" + e.ts(), e.deviceKey(), failEffects);
        }
        Object delay = e.properties().get("timerDelay");
        if (fresh && delay instanceof Number n) {
            fx.schedule(e.deviceKey(), instanceKey, e.ts() + n.longValue());
        }
        return s;
    }

    @Override
    public TreeSet<Long> onTimer(DeviceTimer t, String instanceKey, TreeSet<Long> state, Effects fx) {
        timerSeenAt.add(messagesSeen.get());
        if (boomTimers.contains(t.fireAt())) {
            throw new IllegalStateException("test timer failure");
        }
        insert(fx, "t:" + t.deviceKey() + ":" + t.fireAt(), t.deviceKey(), failTimerEffects);
        return state;
    }

    private void insert(Effects fx, String key, String deviceKey, AtomicInteger failures) {
        try {
            fx.sideEffect(key, () -> {
                jdbc.update("insert into rule_runtime_probe_effect (effect_key, device_key) values (?, ?)", key,
                        deviceKey);
                if (failures.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new org.springframework.transaction.CannotCreateTransactionException(
                            "test: database unreachable");
                }
            });
        } catch (RuntimeException ex) {
            if (wrapEffectFailures) {
                throw new IllegalStateException("alarm failed", ex);
            }
            throw ex;
        }
    }

    @Override
    public byte[] encode(TreeSet<Long> state) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.writeInt(state.size());
            for (long ts : state) {
                out.writeLong(ts);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    @Override
    public TreeSet<Long> decode(byte[] bytes) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int n = in.readInt();
            TreeSet<Long> s = new TreeSet<>();
            for (int i = 0; i < n; i++) {
                s.add(in.readLong());
            }
            return s;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
