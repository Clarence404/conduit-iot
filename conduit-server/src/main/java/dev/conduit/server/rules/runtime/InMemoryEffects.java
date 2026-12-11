package dev.conduit.server.rules.runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * 内存实现：定时器写入槽状态，副作用键按顺序记录并立即执行动作。
 * 供测试与不需要栅栏的场合使用；正式运行时由带租约栅栏的事务实现取代。
 */
public final class InMemoryEffects implements EffectsFactory {

    private final List<String> effectKeys = new ArrayList<>();

    /** 已发出的副作用键（按发出顺序）。 */
    public List<String> effectKeys() {
        return effectKeys;
    }

    @Override
    public Effects create(SlotState state, String deviceKey, String processorId) {
        return new Effects() {
            @Override
            public void schedule(String dk, String instanceKey, long fireAt) {
                state.scheduleTimer(new DeviceTimer(dk, processorId, instanceKey, fireAt));
            }

            @Override
            public void cancelTimers(String dk, String instanceKey) {
                state.cancelTimer(dk, processorId, instanceKey);
            }

            @Override
            public void sideEffect(String effectKey, SideEffect action) {
                effectKeys.add(effectKey);
                action.apply();
            }
        };
    }
}
