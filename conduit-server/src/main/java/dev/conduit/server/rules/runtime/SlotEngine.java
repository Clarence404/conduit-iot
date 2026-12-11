package dev.conduit.server.rules.runtime;

import java.util.Set;

/**
 * 槽内的处理引擎：把设备消息与到期定时器分派给各 {@link KeyedProcessor}，纯内存、确定性。
 * 调用方（持有者线程）保证对同一槽的串行访问。
 */
public final class SlotEngine {

    private final ProcessorRegistry registry;
    private final EffectsFactory effects;

    public SlotEngine(ProcessorRegistry registry, EffectsFactory effects) {
        this.registry = registry;
        this.effects = effects;
    }

    /**
     * 应用一条消息：先按设备最大 ts 标 outOfOrder；再对每个处理器的每个适用实例，
     * 配置版本变了先 onConfigChanged 再 onMessage；不再适用的实例状态（含定时器）丢弃。
     * 完成后把槽的 appliedId 置为事件的 streamId（约定由 apply 设置）并标 dirty。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void apply(SlotState state, DeviceEvent event) {
        String dk = event.deviceKey();
        boolean ooo = event.ts() <= state.maxTs(dk);
        DeviceEvent e = event.withOutOfOrder(ooo);
        for (KeyedProcessor p : registry.all()) {
            Set<String> keys = p.instanceKeys(e);
            for (String stale : state.instanceKeysOf(dk, p.id())) {
                if (!keys.contains(stale)) {
                    state.removeEntry(dk, p.id(), stale);
                    state.cancelTimer(dk, p.id(), stale);
                }
            }
            Effects fx = effects.create(state, dk, p.id());
            // 处理器返回的 Set 顺序不确定（Set.of 每个 JVM 加盐），排序后才能让副作用键序列与状态跨实例一致
            for (String ik : new java.util.TreeSet<>(keys)) {
                SlotState.Entry cur = state.entry(dk, p.id(), ik);
                long cv = p.configVersion(ik);
                Object st = cur == null ? null : cur.state();
                if (cur != null && cur.configVersion() != cv) {
                    st = p.onConfigChanged(ik, st, fx);
                }
                st = p.onMessage(e, ik, st, fx);
                store(state, dk, p.id(), ik, st, cv);
            }
        }
        state.maxTs(dk, Math.max(state.maxTs(dk), event.ts()));
        state.appliedId(event.streamId());
        state.markDirty();
    }

    /**
     * 触发 fireAt ≤ nowMillis 的全部定时器（先移除再回调，回调可重新登记）。
     *
     * @return 触发的定时器数
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public int fireDue(SlotState state, long nowMillis) {
        int fired = 0;
        DeviceTimer t;
        while ((t = state.pollDue(nowMillis)) != null) {
            KeyedProcessor p = registry.get(t.processorId());
            SlotState.Entry cur = state.entry(t.deviceKey(), t.processorId(), t.instanceKey());
            if (p == null || cur == null) {
                state.markDirty();
                continue;
            }
            Effects fx = effects.create(state, t.deviceKey(), t.processorId());
            Object st = p.onTimer(t, t.instanceKey(), cur.state(), fx);
            store(state, t.deviceKey(), t.processorId(), t.instanceKey(), st, cur.configVersion());
            state.markDirty();
            fired++;
        }
        return fired;
    }

    /** 保存回调返回的状态；null 表示不保留。 */
    private static void store(SlotState state, String dk, String pid, String ik, Object st, long cv) {
        if (st == null) {
            state.removeEntry(dk, pid, ik);
        } else {
            state.putEntry(dk, pid, ik, new SlotState.Entry(st, cv));
        }
    }
}
