package dev.conduit.server.batch;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * 批量调用的租约栅栏（V0.4-A3 spec 5.3）：A1 建指令、A2 写期望值的事务在锁设备行 / 影子行之前调用 {@link #hold}，
 * 以「{@code id = ? and lease_owner = ? and lease_until > now}」锁住任务行。
 * <p>为什么需要：执行器认领设备后若停顿（GC、虚拟机暂停、网络分区）超过租约与 stale-claim，新持有者会把该设备
 * 判为「未执行」并重做；没有栅栏时旧执行者醒来后的调用仍会生效，产生两条指令（新 id，设备按 id 去重拦不住）。
 * 有了栅栏，旧执行者的写入事务因租约不再属于它而回滚，「建了指令 / 写了期望值」与「调用时仍持有租约」在同一事务中成立。
 * <p>锁顺序：任务行 → 设备行（A1）/ 影子行（A2），与执行器其他事务（任务行 → 设备记录）一致；不存在先锁设备行再锁任务行的路径。
 * now 每次取应用时钟的当前值（租约以应用时钟计）。
 */
@Component
public class BatchLeaseFence {

    private final BatchJobMapper jobs;
    private final Clock clock;

    public BatchLeaseFence(BatchJobMapper jobs, Clock clock) {
        this.jobs = jobs;
        this.clock = clock;
    }

    /**
     * 在当前事务内锁住任务行并确认租约仍属于调用方。{@code leaseOwner} 为空时什么也不做。
     *
     * @throws BatchLeaseLostException 租约已过期、已被他人持有或任务已不存在（调用方事务随之回滚）
     * @throws IllegalStateException   不在事务中调用（栅栏必须与被保护的写入同一事务）
     */
    public void hold(BatchContext ctx) {
        if (ctx == null || ctx.leaseOwner() == null) {
            return;
        }
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("batch lease fence must run inside the write transaction");
        }
        OffsetDateTime now = clock.instant().atOffset(ZoneOffset.UTC);
        if (jobs.guard(ctx.batchJobId(), ctx.leaseOwner(), now) != 1) {
            throw new BatchLeaseLostException(ctx.batchJobId());
        }
    }
}
