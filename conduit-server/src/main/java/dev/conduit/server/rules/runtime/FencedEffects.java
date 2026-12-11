package dev.conduit.server.rules.runtime;

import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 正式运行时的 {@link EffectsFactory}（spec 6.4）：定时器写入槽状态（随存档保存）；副作用不等存档，
 * 在独立事务中立即执行，事务里先以 {@link StreamLeaseMapper#lockAndCheck} 锁本流租约行并校验 owner 与租约号，
 * 不符则回滚并抛 {@link LeaseLostException}（处理线程据此放弃该流）。
 *
 * <p><b>幂等约定</b>：换主后从存档重放同一段消息会再次发出同样的 effectKey。动作<b>必须</b>在同一事务里、
 * <b>第一步</b>写一行以 effectKey 唯一的记录，之后才做其他写入。cause 链上任何位置的 {@link DuplicateKeyException}
 * 在这里视为「已做过」：副作用事务是原子的，键行已存在说明此前整个动作已经提交；本事务回滚、不报错，
 * 计 {@code effects{result=duplicate}}。正因如此键行必须第一个写：之后的写入撞上别的唯一约束也会被当作「已做过」而静默丢失。
 * 用 {@code ON CONFLICT DO NOTHING} 写键行同样可以（此时动作必须根据影响行数自己跳过其余写入）。
 *
 * <p>其他任何从事务中逃出的异常（数据库不可用 {@code CannotCreateTransactionException}、提交失败
 * {@code TransactionSystemException}、动作出错）包装为 {@link SideEffectFailedException}：副作用没有生效，
 * 处理线程从存档重放，而不是把这条消息当作已处理（否则副作用永久丢失）。
 */
public final class FencedEffects implements EffectsFactory {

    private static final Logger log = LoggerFactory.getLogger(FencedEffects.class);

    private final TransactionTemplate tx;
    private final StreamLeaseMapper leases;
    private final String owner;
    private final StreamRef ref;
    private final long token;
    private final RuleRuntimeMetrics metrics;

    /**
     * @param owner   本实例 id（租约 owner）
     * @param ref     本流
     * @param token   本次认领的租约号（栅栏号）
     * @param metrics 副作用结果计数
     */
    public FencedEffects(TransactionTemplate tx, StreamLeaseMapper leases, String owner, StreamRef ref, long token,
                         RuleRuntimeMetrics metrics) {
        this.tx = tx;
        this.leases = leases;
        this.owner = owner;
        this.ref = ref;
        this.token = token;
        this.metrics = metrics;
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
                run(effectKey, action);
            }
        };
    }

    /**
     * 在带栅栏的事务中执行动作。
     *
     * @throws LeaseLostException        本实例已不再以该租约号持有本流（事务回滚，动作未执行）
     * @throws SideEffectFailedException 事务因其他原因失败，副作用未生效（调用方须从存档重放）
     */
    void run(String effectKey, SideEffect action) {
        try {
            tx.executeWithoutResult(status -> {
                if (!leases.lockAndCheck(ref.epoch(), ref.index(), owner, token)) {
                    status.setRollbackOnly();
                    throw new LeaseLostException(ref, token);
                }
                action.apply();
            });
            metrics.effect("applied");
        } catch (LeaseLostException e) {
            throw e;
        } catch (RuntimeException e) {
            // 动作可能把撞唯一约束包装后再抛出，沿 cause 链找
            if (ExceptionChains.find(e, DuplicateKeyException.class) == null) {
                throw new SideEffectFailedException(ref, effectKey, e);
            }
            metrics.effect("duplicate");
            log.debug("Side effect {} on rule stream {}:{} already done (duplicate key), skipped", effectKey,
                    ref.epoch(), ref.index());
        }
    }
}
