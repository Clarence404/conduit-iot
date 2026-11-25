package dev.conduit.server.command;

import dev.conduit.server.command.CommandTransitions.SweepRule;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.CommandSweepMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 指令超时清扫与保留期清理（V0.4-A1 spec 6.6、5.2），自带一个守护线程，不启用全局 {@code @EnableScheduling}。
 *
 * <p>每 {@code conduit.command.sweep-interval}（默认 2 秒）执行一次，按 {@link CommandTransitions#sweepRules()}：
 * SENT 且 {@code expires_at < now} → TIMED_OUT；PENDING 且 {@code expires_at + dispatch-grace < now} → TIMED_OUT（NO_DISPATCH_REPORT）。
 * 清扫只产生「结果未知」，从不产生 NOT_SENT；之后到达的发送报告或回执仍可改写。
 * 每 24 小时（进程启动后首轮即执行一次）删除 {@code created_at < now - retention} 的记录。
 *
 * <p>跨租户：经 {@code TenantContext.callAsSystemQuietly("command-sweep", …)} 调用 tenant.system 包中的 {@link CommandSweepMapper}，
 * 每轮一次；进入系统模式只记 DEBUG，本类仅在一轮确有改动时记一行 INFO（按语句列出改动数），避免每 2 秒刷一行日志。
 * 语句都是单条带条件的 UPDATE / DELETE，多个 server 实例并行执行也安全。
 * 时间取注入的 {@link Clock}，与流水线写入的 finished_at 同源。
 */
@Component
public class CommandSweeper {

    private static final Logger log = LoggerFactory.getLogger(CommandSweeper.class);

    /** 保留期清理的间隔。 */
    static final Duration PURGE_INTERVAL = Duration.ofDays(1);

    /**
     * 一轮的结果。
     *
     * @param timedOut 本轮改为 TIMED_OUT 的记录数
     * @param purged   本轮删除的记录数（本轮未到清理时间为 0）
     */
    record Result(int timedOut, int purged) {
    }

    private final CommandSweepMapper mapper;
    private final CommandProperties props;
    private final Clock clock;
    /** 上次成功清理的时刻；null 表示本进程尚未清理过。只在持有本对象锁时读写。 */
    private Instant lastPurge;
    private ScheduledExecutorService timer;

    public CommandSweeper(CommandSweepMapper mapper, CommandProperties props, Clock clock) {
        this.mapper = mapper;
        this.props = props;
        this.clock = clock;
    }

    /** 启动清扫线程（守护线程，不阻止 JVM 退出），首轮在一个间隔之后执行。幂等：已在运行时不再新建线程池。 */
    @PostConstruct
    public synchronized void start() {
        if (timer != null && !timer.isShutdown()) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "command-sweeper");
            t.setDaemon(true);
            return t;
        });
        long interval = props.sweepInterval().toMillis();
        timer.scheduleWithFixedDelay(this::runQuietly, interval, interval, TimeUnit.MILLISECONDS);
        log.debug("Command sweeper started: interval={} grace={} retention={}", props.sweepInterval(),
                props.dispatchGrace(), props.retention());
    }

    /** 当前的调度线程池（测试用），未启动时为 null。 */
    synchronized ScheduledExecutorService executor() {
        return timer;
    }

    /** 停止清扫线程；之后可再次 {@link #start()}。 */
    @PreDestroy
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    /**
     * 定时线程的入口：任何失败都不能让异常逃出——ScheduledExecutorService 会因此静默取消后续执行，清扫从此停摆。
     * 运行时异常（多为数据库暂时不可用）记 WARN；Error 等其他 Throwable 记 ERROR（含堆栈）。下一轮照常执行。
     */
    void runQuietly() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("Command sweep failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Command sweep failed unexpectedly, will retry next run", t);
        }
    }

    /**
     * 执行一轮：按清扫规则把到期指令改为 TIMED_OUT；距上次清理满 24 小时（或从未清理）时另做保留期清理。
     * 清理失败时不更新上次清理时刻，下一轮重试。
     */
    synchronized Result runOnce() {
        Instant now = clock.instant();
        return TenantContext.callAsSystemQuietly("command-sweep", () -> {
            Map<String, Integer> perRule = sweep(now);
            int timedOut = perRule.values().stream().mapToInt(Integer::intValue).sum();
            int purged = 0;
            if (lastPurge == null || !now.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
                purged = purge(now);
                lastPurge = now;
            }
            if (timedOut > 0 || purged > 0) {
                log.info("Command sweep: timedOut={} purged={}", perRule, purged);
            } else {
                log.debug("Command sweep: nothing to do");
            }
            return new Result(timedOut, purged);
        });
    }

    /** 立即做一次保留期清理，不看每天一次的节奏（测试与运维排查用）。 */
    synchronized int purgeExpired() {
        Instant now = clock.instant();
        return TenantContext.callAsSystem("command-purge", () -> purge(now));
    }

    /** 按 {@link CommandTransitions#sweepRules()} 逐条执行条件 UPDATE，返回各规则（以源状态命名）的改动数。 */
    private Map<String, Integer> sweep(Instant now) {
        Map<String, Integer> changed = new LinkedHashMap<>();
        for (SweepRule rule : CommandTransitions.sweepRules()) {
            Instant expiresBefore = rule.withGrace() ? now.minus(props.dispatchGrace()) : now;
            changed.put(rule.from().name(),
                    mapper.timeOut(rule.from().name(), rule.failureReason(), odt(expiresBefore), odt(now)));
        }
        return changed;
    }

    /** 删除超过保留期的记录，返回删除数。 */
    private int purge(Instant now) {
        return mapper.purgeCreatedBefore(odt(now.minus(props.retention())));
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
