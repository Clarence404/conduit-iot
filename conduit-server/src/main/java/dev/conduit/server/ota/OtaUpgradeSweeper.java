package dev.conduit.server.ota;

import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.OtaSweepMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * OTA 升级超时清扫与保留期清理（V0.4-C spec 4.3），自带一个守护线程（SmartLifecycle），不启用全局 {@code @EnableScheduling}；
 * 结构参照 V0.4-B 的 {@code CredentialRotationSweeper}。
 *
 * <p>每 {@code conduit.ota.sweep-interval}（默认 10 秒）一轮，经 {@code TenantContext.callAsSystemQuietly("ota-sweep", …)}
 * 用 tenant.system 包中的 {@link OtaSweepMapper} 跨租户执行两条条件 UPDATE（各最多 {@code sweep-batch} 条）：
 * NOTIFIED 超过 {@code ack-timeout}（默认 2 分钟）没有任何进度 → TIMED_OUT(NO_ACK)；NOTIFIED / IN_PROGRESS 已过有效期 →
 * TIMED_OUT(NO_RESULT)。两者都写 finished_at。TIMED_OUT 是暂定终态：之后设备上报目标版本仍可改写为 SUCCEEDED（见 {@link OtaInformHandler}）。
 * 条件更新保证多个 server 实例并行时每条只改一次。超时后令牌随之失效（下载只接受进行中的升级）。
 * <p>每 24 小时（启动后首轮即执行一次）删除创建早于 {@code retention} 的终态记录。
 * <p>每轮另删除创建早于 {@code staging-ttl}（默认 24 小时）仍未保存的暂存固件包（选中即上传后没有保存，最多 {@code sweep-batch} 个）。
 * <p>日志：进入系统模式只记 DEBUG（{@code callAsSystemQuietly} 的第五个使用者）；一轮确有改动时记一行 INFO（条数），否则 DEBUG。
 */
@Component
public class OtaUpgradeSweeper implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OtaUpgradeSweeper.class);

    /** 跨租户系统模式的用途标识。 */
    static final String PURPOSE = "ota-sweep";
    /** 保留期清理的间隔。 */
    static final Duration PURGE_INTERVAL = Duration.ofDays(1);

    /**
     * 一轮的结果。
     *
     * @param noAck    本轮记为 TIMED_OUT(NO_ACK) 的条数
     * @param noResult 本轮记为 TIMED_OUT(NO_RESULT) 的条数
     * @param purged   本轮删除的终态记录数（未到清理时间为 0）
     * @param stagingPurged 本轮删除的过期暂存固件包数
     */
    record Result(int noAck, int noResult, int purged, int stagingPurged) {
    }

    private final OtaSweepMapper mapper;
    private final OtaProperties props;
    private final Clock clock;
    /** 上次成功清理的时刻；null 表示本进程尚未清理过。只在持有本对象锁时读写。 */
    private Instant lastPurge;
    private ScheduledExecutorService timer;

    public OtaUpgradeSweeper(OtaSweepMapper mapper, OtaProperties props, Clock clock) {
        this.mapper = mapper;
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
            Thread t = new Thread(r, "ota-upgrade-sweeper");
            t.setDaemon(true);
            return t;
        });
        long interval = props.sweepInterval().toMillis();
        timer.scheduleWithFixedDelay(this::runQuietly, interval, interval, TimeUnit.MILLISECONDS);
        log.debug("OTA upgrade sweeper started: interval={} batch={} ackTimeout={} retention={}",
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
            log.warn("OTA upgrade sweep failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("OTA upgrade sweep failed unexpectedly, will retry next run", t);
        }
    }

    /**
     * 执行一轮：两条超时 UPDATE、一条过期暂存包 DELETE；距上次清理满 24 小时（或从未清理）时另做保留期清理。
     * 任一语句失败整轮抛出（由 {@link #runQuietly} 记 WARN），已执行的语句各自已提交；清理失败时不更新上次清理时刻，下一轮重试。
     */
    synchronized Result runOnce() {
        Instant now = clock.instant();
        OffsetDateTime at = odt(now);
        int noAck = TenantContext.callAsSystemQuietly(PURPOSE,
                () -> mapper.timeOutNoAck(odt(now.minus(props.ackTimeout())), at, props.sweepBatch()));
        int noResult = TenantContext.callAsSystemQuietly(PURPOSE,
                () -> mapper.timeOutNoResult(at, props.sweepBatch()));
        int stagingPurged = TenantContext.callAsSystemQuietly(PURPOSE,
                () -> mapper.purgeStagedBefore(odt(now.minus(props.stagingTtl())), props.sweepBatch()));
        int purged = 0;
        if (lastPurge == null || !now.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
            purged = TenantContext.callAsSystemQuietly(PURPOSE,
                    () -> mapper.purgeTerminalBefore(odt(now.minus(props.retention()))));
            lastPurge = now;
        }
        if (noAck > 0 || noResult > 0 || purged > 0 || stagingPurged > 0) {
            log.info("OTA upgrade sweep: timedOutNoAck={} timedOutNoResult={} purged={} stagingPurged={}", noAck,
                    noResult, purged, stagingPurged);
        } else {
            log.debug("OTA upgrade sweep: nothing changed");
        }
        return new Result(noAck, noResult, purged, stagingPurged);
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
