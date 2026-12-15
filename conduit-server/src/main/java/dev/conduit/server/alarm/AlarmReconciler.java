package dev.conduit.server.alarm;

import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.AlarmReconcileMapper;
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
 * 告警对账与保留期清理（V0.5-B spec 4.1、4.2），自带一个守护线程（SmartLifecycle），不启用全局 {@code @EnableScheduling}；
 * 结构参照 {@code OtaUpgradeSweeper}。
 *
 * <p><b>对账</b>：每 {@code conduit.alarm.reconcile-interval}（默认 60 秒）一轮，经
 * {@code TenantContext.callAsSystemQuietly("alarm-reconcile", …)} 用 tenant.system 包中的 {@link AlarmReconcileMapper}
 * 跨租户把「不再适用」的活跃告警记为已恢复（恢复时刻为发现时刻、写 RECOVERED 事件，已确认的同时关闭并写 CLOSED 事件），
 * 原因依次为「规则已删除」「规则已停用」「设备已停用」「设备已退役」「设备已不在规则范围」（先成立的先记）。
 * 规则与设备的接口不在自己的事务里改告警，由这里统一处理，避免两处逻辑。<b>不写通知</b>：这是管理性结束，spec 未要求通知。
 *
 * <p><b>清理</b>：每 24 小时（启动后首轮即执行一次）删除关闭时刻早于 {@code retention}（默认 90 天）的告警（时间线与通知级联删除；
 * 活跃与待确认的不删），以及创建早于 {@code retention} 的副作用键行；分批删除，每批最多 {@value #PURGE_BATCH} 条。
 *
 * <p>多实例并行安全：恢复是带源状态条件的单条语句，清理是幂等的删除。日志：进入系统模式只记 DEBUG
 * （{@code callAsSystemQuietly} 的使用者之一）；一轮确有改动时记一行 INFO（条数），否则 DEBUG。
 */
@Component
public class AlarmReconciler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AlarmReconciler.class);

    /** 跨租户系统模式的用途标识。 */
    static final String PURPOSE = "alarm-reconcile";
    /** 保留期清理的间隔。 */
    static final Duration PURGE_INTERVAL = Duration.ofDays(1);
    /** 清理每批删除的最大条数。 */
    static final int PURGE_BATCH = 5000;

    static final String REASON_RULE_DELETED = "规则已删除";
    static final String REASON_RULE_DISABLED = "规则已停用";
    static final String REASON_DEVICE_DISABLED = "设备已停用";
    static final String REASON_DEVICE_RETIRED = "设备已退役";
    static final String REASON_OUT_OF_SCOPE = "设备已不在规则范围";

    /**
     * 一次清理的结果。
     *
     * @param alarms 删除的告警条数
     * @param keys   删除的副作用键行条数
     */
    record Purged(int alarms, int keys) {
    }

    private final AlarmReconcileMapper mapper;
    private final AlarmProperties props;
    private final Clock clock;
    /** 上次成功清理的时刻；null 表示本进程尚未清理过。只在持有本对象锁时读写。 */
    private Instant lastPurge;
    private ScheduledExecutorService timer;

    public AlarmReconciler(AlarmReconcileMapper mapper, AlarmProperties props, Clock clock) {
        this.mapper = mapper;
        this.props = props;
        this.clock = clock;
    }

    /** 启动对账线程（守护线程），首轮在一个间隔之后执行。幂等：已在运行时不再新建线程池。 */
    @Override
    public synchronized void start() {
        if (timer != null && !timer.isShutdown()) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "alarm-reconciler");
            t.setDaemon(true);
            return t;
        });
        long interval = props.reconcileInterval().toMillis();
        timer.scheduleWithFixedDelay(this::runQuietly, interval, interval, TimeUnit.MILLISECONDS);
        log.debug("Alarm reconciler started: interval={} retention={}", props.reconcileInterval(), props.retention());
    }

    /** 停止对账线程；之后可再次 {@link #start()}。 */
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
     * 定时线程的入口：任何失败都不能让异常逃出（ScheduledExecutorService 会因此静默取消后续执行）。
     * 运行时异常（多为数据库暂时不可用）记 WARN；其他 Throwable 记 ERROR。下一轮照常执行。
     */
    void runQuietly() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("Alarm reconcile failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Alarm reconcile failed unexpectedly, will retry next run", t);
        }
    }

    /**
     * 执行一轮：对账；距上次清理满 24 小时（或从未清理）时另做保留期清理。清理失败时不更新上次清理时刻，下一轮重试。
     * 有改动时记一行 INFO（恢复条数与清理条数）。
     */
    synchronized void runOnce() {
        int recovered = reconcile();
        Purged purged = new Purged(0, 0);
        Instant now = clock.instant();
        if (lastPurge == null || !now.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
            purged = purge();
            lastPurge = now;
        }
        if (recovered > 0 || purged.alarms() > 0 || purged.keys() > 0) {
            log.info("Alarm reconcile: recovered={} purgedAlarms={} purgedKeys={}", recovered, purged.alarms(),
                    purged.keys());
        } else {
            log.debug("Alarm reconcile: nothing changed");
        }
    }

    /**
     * 对账：按固定顺序把五类「不再适用」的活跃告警记为已恢复（先成立的原因先记，已恢复的不会被后面的语句再改）。
     *
     * @return 本轮恢复的告警条数
     */
    int reconcile() {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        return TenantContext.callAsSystemQuietly(PURPOSE, () ->
                mapper.recoverRuleDeleted(now, REASON_RULE_DELETED)
                        + mapper.recoverRuleDisabled(now, REASON_RULE_DISABLED)
                        + mapper.recoverDeviceDisabled(now, REASON_DEVICE_DISABLED)
                        + mapper.recoverDeviceRetired(now, REASON_DEVICE_RETIRED)
                        + mapper.recoverOutOfScope(now, REASON_OUT_OF_SCOPE));
    }

    /** 保留期清理：分批删除已关闭超过保留期的告警与过期的副作用键行。 */
    Purged purge() {
        OffsetDateTime cutoff = OffsetDateTime.ofInstant(clock.instant().minus(props.retention()), ZoneOffset.UTC);
        return TenantContext.callAsSystemQuietly(PURPOSE, () -> {
            int alarms = drain(() -> mapper.purgeClosedBefore(cutoff, PURGE_BATCH));
            int keys = drain(() -> mapper.purgeKeysBefore(cutoff, PURGE_BATCH));
            return new Purged(alarms, keys);
        });
    }

    /** 重复执行删除语句直到某次不足一批，返回累计删除条数。 */
    private static int drain(java.util.function.IntSupplier deleteBatch) {
        int total = 0;
        int n;
        do {
            n = deleteBatch.getAsInt();
            total += n;
        } while (n >= PURGE_BATCH);
        return total;
    }
}
