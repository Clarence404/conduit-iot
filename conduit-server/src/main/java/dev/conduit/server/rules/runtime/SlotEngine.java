package dev.conduit.server.rules.runtime;

import java.util.Set;

/**
 * 槽内的处理引擎：把设备消息与到期定时器分派给各 {@link KeyedProcessor}，纯内存、确定性。
 * 调用方（持有者线程）保证对同一槽的串行访问。
 */
public final class SlotEngine {

    private final ProcessorRegistry registry;
    private final EffectsFactory effects;
    private long orphanTimers;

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
     * 触发 fireAt ≤ nowMillis 的定时器。先把本次到期的全部定时器取出，再逐个回调（回调前已从槽中移除）；
     * 回调中新登记的定时器即使已到期（fireAt ≤ now）也留到下一次调用，避免处理器以 fireAt = now 重新登记造成死循环。
     * 状态已不存在（处理器返回 null 但留下了定时器）的定时器直接删除并计入 {@link #orphanTimers()}，不回调。
     *
     * @return 触发（实际回调）的定时器数
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public int fireDue(SlotState state, long nowMillis) {
        java.util.List<DeviceTimer> due = new java.util.ArrayList<>();
        DeviceTimer t;
        while ((t = state.pollDue(nowMillis)) != null) {
            due.add(t);
        }
        int fired = 0;
        for (int i = 0; i < due.size(); i++) {
            t = due.get(i);
            try {
                KeyedProcessor p = registry.get(t.processorId());
                SlotState.Entry cur = state.entry(t.deviceKey(), t.processorId(), t.instanceKey());
                if (p == null || cur == null) {
                    if (p != null) {
                        orphanTimers++;
                    }
                    state.markDirty();
                    continue;
                }
                Effects fx = effects.create(state, t.deviceKey(), t.processorId());
                Object st = p.onTimer(t, t.instanceKey(), cur.state(), fx);
                store(state, t.deviceKey(), t.processorId(), t.instanceKey(), st, cur.configVersion());
                state.markDirty();
                fired++;
            } catch (RuntimeException e) {
                // 已取出但尚未回调的定时器放回槽中（不覆盖回调期间新登记的同键定时器），下一轮再触发
                for (int j = i + 1; j < due.size(); j++) {
                    DeviceTimer r = due.get(j);
                    if (!state.hasTimer(r.deviceKey(), r.processorId(), r.instanceKey())) {
                        state.scheduleTimer(r);
                    }
                }
                state.markDirty();
                throw e;
            }
        }
        return fired;
    }

    /** 因状态已不存在而被丢弃的孤儿定时器累计数。 */
    public long orphanTimers() {
        return orphanTimers;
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
