package dev.conduit.server.credential;

import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.CredentialSweepMapper;
import dev.conduit.server.tenant.system.CredentialSweepMapper.DueRotation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 凭据轮换过期清扫与保留期清理（V0.4-B spec 4.5），自带一个守护线程（SmartLifecycle），不启用全局 {@code @EnableScheduling}；
 * 结构参照 A1 的 {@code CommandSweeper}。
 *
 * <p>每 {@code conduit.credential.sweep-interval}（默认 10 秒）一轮：经 {@code TenantContext.callAsSystemQuietly("credential-sweep", …)}
 * 用 tenant.system 包中的 {@link CredentialSweepMapper#selectDue} 跨租户取最多 {@code sweep-batch} 条到期轮换——
 * PENDING 超过确认超时（或已过有效期）→ EXPIRED(NO_ACK)；ACKED 超过有效期 → EXPIRED(NO_RECONNECT)。
 * 逐条在独立事务中按锁顺序锁设备行、以带源状态的条件 UPDATE 置 EXPIRED，并只在待生效列仍属于该轮换时清空；
 * 提交后清身份缓存（尽力而为），使过期的待生效密钥立即不能再用于鉴权。条件更新保证多个 server 实例并行时每条只过期一次。
 * 单条失败不影响其余，本轮结束汇总记一行 WARN。
 * <p>每 24 小时（启动后首轮即执行一次）删除创建早于 {@code retention} 的终态记录。
 * <p>日志：进入系统模式只记 DEBUG（{@code callAsSystemQuietly} 的第四个使用者）；一轮确有改动时记一行 INFO（条数），否则 DEBUG。
 */
@Component
public class CredentialRotationSweeper implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(CredentialRotationSweeper.class);

    /** 跨租户系统模式的用途标识。 */
    static final String PURPOSE = "credential-sweep";
    /** 保留期清理的间隔。 */
    static final Duration PURGE_INTERVAL = Duration.ofDays(1);

    /**
     * 一轮的结果。
     *
     * @param expired 本轮改为 EXPIRED 的条数
     * @param failed  处理失败的条数（下一轮重试）
     * @param purged  本轮删除的终态记录数（未到清理时间为 0）
     */
    record Result(int expired, int failed, int purged) {
    }

    private final CredentialSweepMapper mapper;
    private final DeviceIdentityCache identityCache;
    private final TransactionTemplate tx;
    private final CredentialProperties props;
    private final Clock clock;
    /** 上次成功清理的时刻；null 表示本进程尚未清理过。只在持有本对象锁时读写。 */
    private Instant lastPurge;
    private ScheduledExecutorService timer;

    public CredentialRotationSweeper(CredentialSweepMapper mapper, DeviceIdentityCache identityCache,
                                     TransactionTemplate tx, CredentialProperties props, Clock clock) {
        this.mapper = mapper;
        this.identityCache = identityCache;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    /** 启动清扫线程（守护线程，不阻止 JVM 退出），首轮在一个间隔之后执行。幂等：已在运行时不再新建线程池。 */
    @Override
    public synchronized void start() {
        if (timer != null && !timer.isShutdown()) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "credential-sweeper");
            t.setDaemon(true);
            return t;
        });
        long interval = props.sweepInterval().toMillis();
        timer.scheduleWithFixedDelay(this::runQuietly, interval, interval, TimeUnit.MILLISECONDS);
        log.debug("Credential rotation sweeper started: interval={} batch={} ackTimeout={} retention={}",
                props.sweepInterval(), props.sweepBatch(), props.ackTimeout(), props.retention());
    }

    /** 停止清扫线程；之后可再次 {@link #start()}。 */
    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null && !timer.isShutdown();
    }

    /**
     * 定时线程的入口：任何失败都不能让异常逃出——ScheduledExecutorService 会因此静默取消后续执行。
     * 运行时异常（多为数据库暂时不可用）记 WARN；其他 Throwable 记 ERROR（含堆栈）。下一轮照常执行。
     */
    void runQuietly() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("Credential rotation sweep failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Credential rotation sweep failed unexpectedly, will retry next run", t);
        }
    }

    /**
     * 执行一轮：查到期轮换并逐条过期；距上次清理满 24 小时（或从未清理）时另做保留期清理。
     * 查询失败整轮抛出（由 {@link #runQuietly} 记 WARN）；清理失败时不更新上次清理时刻，下一轮重试。
     */
    synchronized Result runOnce() {
        Instant now = clock.instant();
        OffsetDateTime at = odt(now);
        List<DueRotation> due = TenantContext.callAsSystemQuietly(PURPOSE,
                () -> mapper.selectDue(odt(now.minus(props.ackTimeout())), at, props.sweepBatch()));
        int expired = 0;
        int failed = 0;
        RuntimeException lastFailure = null;
        for (DueRotation row : due) {
            try {
                if (expire(row, at)) {
                    expired++;
                    evictQuietly(row.deviceKey());
                }
            } catch (RuntimeException e) {
                failed++;
                lastFailure = e;
            }
        }
        int purged = 0;
        if (lastPurge == null || !now.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
            purged = TenantContext.callAsSystemQuietly(PURPOSE,
                    () -> mapper.purgeTerminalBefore(odt(now.minus(props.retention()))));
            lastPurge = now;
        }
        if (expired > 0 || purged > 0) {
            log.info("Credential rotation sweep: expired={} purged={}", expired, purged);
        } else {
            log.debug("Credential rotation sweep: due={} nothing changed", due.size());
        }
        if (failed > 0) {
            log.warn("Credential rotation sweep failed for {} rotation(s), will retry next round: {}", failed,
                    String.valueOf(lastFailure));
        }
        return new Result(expired, failed, purged);
    }

    /**
     * 在独立事务中过期一条轮换：锁设备行 → 条件 UPDATE（源状态为查询时的状态）→ 待生效列仍属于它时清空。
     *
     * @return 是否确实改为 EXPIRED（状态已变或设备已删除为 false）
     */
    private boolean expire(DueRotation row, OffsetDateTime at) {
        String reason = CredentialRotation.PENDING.equals(row.state())
                ? CredentialRotation.REASON_NO_ACK : CredentialRotation.REASON_NO_RECONNECT;
        Boolean changed = TenantContext.callAsSystemQuietly(PURPOSE, () -> tx.execute(status -> {
            if (mapper.lockDevice(row.tenantId(), row.deviceId()) == null) {
                return false;
            }
            if (mapper.expire(row.tenantId(), row.id(), row.state(), reason, at) != 1) {
                return false;
            }
            mapper.clearPendingIfRotation(row.tenantId(), row.deviceId(), row.id());
            return true;
        }));
        if (Boolean.TRUE.equals(changed)) {
            log.debug("Credential rotation expired: id={} deviceKey={} reason={}", row.id(), row.deviceKey(), reason);
            return true;
        }
        return false;
    }

    private void evictQuietly(String deviceKey) {
        try {
            identityCache.evict(deviceKey);
        } catch (RuntimeException e) {
            // 缓存过时不会误放行：提升路径锁库复核，待生效列已清空时拒绝并清缓存
            log.warn("Failed to evict identity cache after rotation expiry for {}: {}", deviceKey, e.toString());
        }
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
