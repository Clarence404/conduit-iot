package dev.conduit.server.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.report.ReportCalendar.Period;
import dev.conduit.server.report.ReportCalendar.Rule;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ReportScheduleSystemMapper;
import dev.conduit.server.tenant.system.ReportScheduleSystemMapper.DueSchedule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 报表计划的后台线程（V0.6-C spec 5.2、5.3、5.6）：一个守护线程 {@code report-scheduler}（SmartLifecycle，不用
 * {@code @EnableScheduling}）；{@code conduit.report.executor.enabled=false} 时不启动，接口照常（测试手动调用各方法）。
 *
 * <p>循环每 {@code run-poll}（5 秒）醒来一次，{@link #wake()} 可提前唤醒（「立即运行」插入后调用）：
 * <ul>
 *   <li>距上次入队满 {@code schedule-poll}（30 秒）时执行 {@link #enqueueDue()}；</li>
 *   <li>启动后首轮及之后每 24 小时执行 {@link #purgeExpired()}；</li>
 *   <li>每轮在入队之后执行一次生成（{@link ReportGenerationWorker#runOnce()}，至多 5 条），接着执行一次发送
 *   （{@link ReportSendWorker#runOnce()}，至多 5 条，没有邮件通道时不认领）：刚生成的与退避到期的 READY 行一起取回。</li>
 * </ul>
 *
 * <p><b>入队恰好一次</b>：整轮在 {@code TenantContext.callAsSystemQuietly("report-schedule", …)} 的一个事务内，
 * 以 {@code for update skip locked} 锁住到期计划（最多 100 条，以数据库 {@code now()} 判断到期）；租户非 ACTIVE 时只把
 * {@code next_run_at} 推到下一个触发时刻（不停用计划）；否则取最近一个触发时刻 T（错过的周期只补最近一个），按
 * {@code periodFor(T)} 插入定时运行（{@code on conflict do nothing}，唯一索引保证每个周期一条），再把 {@code next_run_at}
 * 推到现在之后的下一个触发时刻。有入队时记一行 INFO（条数）。
 *
 * <p><b>保留期清理</b>：删除创建早于 {@code retention}（90 天，按应用时钟计算截止时刻）的运行记录，每批 1,000 行，
 * 有删除时一行 INFO。
 */
@Component
public class ReportScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ReportScheduler.class);

    /** 跨租户系统模式的用途标识（{@code callAsSystemQuietly} 的第九处使用者）。 */
    public static final String PURPOSE = "report-schedule";
    /** 每轮入队最多处理的计划数。 */
    static final int ENQUEUE_LIMIT = 100;
    /** 保留期清理每批删除的行数。 */
    static final int PURGE_BATCH = 1000;
    /** 保留期清理的间隔。 */
    static final Duration PURGE_INTERVAL = Duration.ofDays(1);
    /** 同类 WARN 的最短间隔。 */
    static final Duration WARN_INTERVAL = Duration.ofMinutes(1);

    private final ReportScheduleSystemMapper mapper;
    private final ReportProperties props;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final ReportGenerationWorker generation;
    private final ReportSendWorker send;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition signal = lock.newCondition();
    /** 是否已被唤醒（持有 lock 时读写）。 */
    private boolean woken;

    /** 后台线程；只在持有本对象监视器时读写。 */
    private Thread worker;
    private volatile boolean running;
    /** 上次入队、上次清理的时刻；只由后台线程读写。 */
    private Instant lastEnqueue;
    private Instant lastPurge;
    /** 上次记 WARN、ERROR 的时刻；只在持有本对象监视器时读写。 */
    private Instant lastWarn;
    private Instant lastError;

    public ReportScheduler(ReportScheduleSystemMapper mapper, ReportProperties props, ObjectMapper json,
                           PlatformTransactionManager txManager, Clock clock, ReportGenerationWorker generation,
                           ReportSendWorker send) {
        this.mapper = mapper;
        this.generation = generation;
        this.send = send;
        this.props = props;
        this.json = json;
        this.tx = new TransactionTemplate(txManager);
        this.clock = clock;
    }

    /** 启动后台线程（守护线程）；执行器关闭时不启动，只记 DEBUG。幂等。 */
    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (!props.executor().enabled()) {
            log.debug("Report executor disabled on this instance");
            return;
        }
        running = true;
        worker = new Thread(this::loop, "report-scheduler");
        worker.setDaemon(true);
        worker.start();
        log.debug("Report scheduler started: schedulePoll={} runPoll={} retention={}", props.schedulePoll(),
                props.runPoll(), props.retention());
    }

    /** 停止后台线程（中断当前等待；进行中的事务回滚或提交后线程退出），最多等 10 秒。 */
    @Override
    public void stop() {
        Thread t;
        synchronized (this) {
            running = false;
            t = worker;
            worker = null;
        }
        if (t != null) {
            t.interrupt();
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** 提前唤醒后台线程（不等 run-poll）；线程未运行时无作用。 */
    public void wake() {
        lock.lock();
        try {
            woken = true;
            signal.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** 后台循环：每轮执行 {@link #tick()}，然后等待 run-poll 或被唤醒。任何异常都不逃出循环。 */
    private void loop() {
        while (running) {
            try {
                tick();
            } catch (RuntimeException e) {
                warn("Report scheduler round failed: {}", e.toString());
            } catch (Throwable t) {
                error("Report scheduler round failed unexpectedly, will retry next run", t);
            }
            if (!await(props.runPoll())) {
                return;
            }
        }
    }

    /** 等待 timeout 或被唤醒；被中断时返回 false（线程应退出）。 */
    private boolean await(Duration timeout) {
        lock.lock();
        try {
            long nanos = timeout.toNanos();
            while (!woken && nanos > 0 && running) {
                nanos = signal.awaitNanos(nanos);
            }
            woken = false;
            return running;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 一轮：到时间则入队、到时间则清理，然后生成一批（至多 5 条），再发送一批（至多 5 条）。
     * 各步各自兜底：一步出错（如清理遇到锁超时）只记 WARN，不让其余步骤饿死；清理失败时下一轮再试。
     */
    void tick() {
        Instant now = clock.instant();
        if (lastEnqueue == null || !now.isBefore(lastEnqueue.plus(props.schedulePoll()))) {
            lastEnqueue = now;
            step("enqueue", this::enqueueDue);
        }
        if (lastPurge == null || !now.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
            if (step("purge", this::purgeExpired)) {
                lastPurge = now;
            }
        }
        step("generate", generation::runOnce);
        step("send", send::runOnce);
    }

    /** 执行一步，运行时异常记 WARN（每分钟最多一条）；返回是否成功。Error 照常抛出，由循环外层处理。 */
    private boolean step(String name, java.util.function.IntSupplier action) {
        try {
            action.getAsInt();
            return true;
        } catch (RuntimeException e) {
            warn("Report scheduler step {} failed: {}", name, e.toString());
            return false;
        }
    }

    /**
     * 扫描到期计划并入队（spec 5.2），整轮一个事务。
     *
     * @return 本轮新插入的定时运行条数（唯一冲突跳过的不计）
     */
    public int enqueueDue() {
        Integer inserted = TenantContext.callAsSystemQuietly(PURPOSE, () -> tx.execute(status -> {
            Instant now = mapper.dbNow();
            List<DueSchedule> due = mapper.lockDue(ENQUEUE_LIMIT);
            int n = 0;
            for (DueSchedule s : due) {
                Rule rule;
                try {
                    rule = ReportCalendar.rule(s);
                } catch (DateTimeException | IllegalArgumentException | NullPointerException e) {
                    // 计划写入时已校验；到这里说明数据被直接改坏。自动停用，避免每轮重复锁定与告警
                    mapper.autoDisable(s.getId(), ReportSchedule.DISABLED_INVALID_RULE);
                    log.info("Report schedule auto-disabled: schedule={} name={} type={} reason={} ({})", s.getId(),
                            s.getName(), s.getType(), ReportSchedule.DISABLED_INVALID_RULE, e.getClass().getSimpleName());
                    continue;
                }
                Instant next = ReportCalendar.nextTriggerAfter(rule, now);
                if (s.isTenantActive()) {
                    Instant trigger = ReportCalendar.lastTriggerAtOrBefore(rule, now);
                    n += mapper.insertScheduledRun(scheduledRun(s, ReportCalendar.periodFor(rule, trigger)));
                }
                mapper.advance(s.getId(), next);
            }
            return n;
        }));
        int count = inserted == null ? 0 : inserted;
        if (count > 0) {
            log.info("Report runs enqueued: {}", count);
        }
        return count;
    }

    /** 构造一条定时运行：周期、标签与定义快照。 */
    private ReportRun scheduledRun(DueSchedule s, Period period) {
        ReportRun run = new ReportRun();
        run.setTenantId(s.getTenantId());
        run.setScheduleId(s.getId());
        run.setPeriodStart(odt(period.start()));
        run.setPeriodEnd(odt(period.end()));
        run.setPeriodLabel(period.label());
        run.setDefinition(ReportDefinition.of(s, s.getScope()).toJson(json));
        return run;
    }

    /**
     * 删除超过保留期的运行记录（spec 5.6），每批 1,000 行直到删完；每批各自提交。
     *
     * @return 删除的总行数
     */
    public int purgeExpired() {
        Instant cutoff = clock.instant().minus(props.retention());
        int total = 0;
        while (true) {
            int n = TenantContext.callAsSystemQuietly(PURPOSE, () -> mapper.deleteRunsBefore(cutoff, PURGE_BATCH));
            total += n;
            if (n < PURGE_BATCH) {
                break;
            }
        }
        if (total > 0) {
            log.info("Report runs purged: {}", total);
        }
        return total;
    }

    /** WARN 每分钟最多一条，其余降为 DEBUG。 */
    private synchronized void warn(String format, Object... args) {
        Instant now = clock.instant();
        if (lastWarn == null || !now.isBefore(lastWarn.plus(WARN_INTERVAL))) {
            lastWarn = now;
            log.warn(format, args);
        } else if (log.isDebugEnabled()) {
            log.debug(format, args);
        }
    }

    /** 循环里的意外错误：ERROR（带堆栈）每分钟最多一条，其余降为 DEBUG，避免持续故障时每 5 秒刷一条堆栈。 */
    private synchronized void error(String message, Throwable t) {
        Instant now = clock.instant();
        if (lastError == null || !now.isBefore(lastError.plus(WARN_INTERVAL))) {
            lastError = now;
            log.error(message, t);
        } else if (log.isDebugEnabled()) {
            log.debug("{}: {}", message, t.toString());
        }
    }

    private static OffsetDateTime odt(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
