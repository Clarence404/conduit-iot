package dev.conduit.server.rules.runtime;

import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 正式运行时的 {@link EffectsFactory}（spec 6.4）：定时器写入槽状态（随存档保存）；副作用不等存档，
 * 在独立事务中立即执行，事务里先以 {@link StreamLeaseMapper#lockAndCheck} 锁本流租约行并校验 owner 与租约号，
 * 不符则回滚并抛 {@link LeaseLostException}（处理线程据此放弃该流）。
 *
 * <p>副作用动作须以确定性键的唯一约束保证幂等（重放撞约束视为已做过）：换主后从存档重放同一段消息会再次发出同样的键。
 * 动作内的数据库写入与栅栏在同一事务（同一连接），租约在事务期间不可能被他人认领（认领要等行锁）。
 */
public final class FencedEffects implements EffectsFactory {

    private final TransactionTemplate tx;
    private final StreamLeaseMapper leases;
    private final String owner;
    private final StreamRef ref;
    private final long token;

    /**
     * @param owner 本实例 id（租约 owner）
     * @param ref   本流
     * @param token 本次认领的租约号（栅栏号）
     */
    public FencedEffects(TransactionTemplate tx, StreamLeaseMapper leases, String owner, StreamRef ref, long token) {
        this.tx = tx;
        this.leases = leases;
        this.owner = owner;
        this.ref = ref;
        this.token = token;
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
                run(action);
            }
        };
    }

    /**
     * 在带栅栏的事务中执行动作。
     *
     * @throws LeaseLostException 本实例已不再以该租约号持有本流（事务回滚，动作未执行）
     */
    void run(SideEffect action) {
        tx.executeWithoutResult(status -> {
            if (!leases.lockAndCheck(ref.epoch(), ref.index(), owner, token)) {
                status.setRollbackOnly();
                throw new LeaseLostException(ref, token);
            }
            action.apply();
        });
    }
}
