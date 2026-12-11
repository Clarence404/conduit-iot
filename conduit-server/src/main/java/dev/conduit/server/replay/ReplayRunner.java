package dev.conduit.server.replay;

import dev.conduit.common.bus.Delivery;
import dev.conduit.server.bus.BusLayoutService;
import dev.conduit.server.pipeline.Backoff;
import dev.conduit.server.pipeline.ProcessingAbortedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 遥测重放执行者（分布式部署 spec 6.5）：每个 server 实例一个，自带守护线程，不启用全局 {@code @EnableScheduling}。
 *
 * <p>轮询线程每 {@code conduit.replay.poll}（默认 2 秒）尝试认领「RUNNING 且租约为空或已过期」的任务（租约默认 30 秒），
 * 认领到就在本线程上分批执行：从记录的 cursor_id 之后（为空则从区间起点）读一批 → 处理 → 写回断点与计数增量，
 * 批间检查取消标志，读完即置为 SUCCEEDED。执行期间另一条守护线程每 {@code conduit.replay.heartbeat}（默认 10 秒）续期，
 * 与批处理解耦：一批内的可恢复错误最长退避约 90 秒，期间租约不能过期，否则会出现两个执行者。
 *
 * <p>失去租约的处理一律是「立即停止、不收尾」：续期返回 false 或出错时置中止标志并中断执行线程（退避中的等待随之结束），
 * 写进度返回 false 时直接停止；任务留给下一个认领者从断点续跑（写入幂等，重做一段无害）。
 * 停止本组件（进程退出）同样不收尾，租约到期后由其他实例接手。
 *
 * <p>布局服务启用时，本实例读到总线布局之前不认领：此时可读流只有旧单流，认领到的任务会什么都没重放就记为 SUCCEEDED。
 *
 * <p>表不带 tenant_id，认领与续期无需绑定租户或进入系统模式。认领成功、完成、失败各记一行 INFO，不记报文。
 */
@Component
public class ReplayRunner implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ReplayRunner.class);

    /** owner 中主机名部分的最大长度，保证整体不超过 lease_owner 的 128 字符。 */
    private static final int MAX_HOST_LENGTH = 100;

    /** 停止时等待轮询线程退出的上限。 */
    private static final long STOP_JOIN_MILLIS = 5_000;

    private final ReplayJobStore store;
    private final ReplayService service;
    private final ReplayProperties props;
    private final Clock clock;
    private final String owner;
    /** 总线布局是否就绪；为 false 时不认领任务。 */
    private final BooleanSupplier layoutReady;

    private final Object lifecycle = new Object();
    private volatile boolean running;
    /** 轮询线程；只在持有 lifecycle 锁时读写。 */
    private Thread poller;
    /** 正在执行的任务，没有时为 null；停止时据此中止。 */
    private volatile Execution current;

    /** Spring 装配：布局服务存在时等它就绪再认领，关闭布局服务（conduit.bus.layout.enabled=false）时不等待。 */
    @Autowired
    public ReplayRunner(ReplayJobStore store, ReplayService service, ReplayProperties props, Clock clock,
                        ObjectProvider<BusLayoutService> layoutService) {
        this(store, service, props, clock, defaultOwner(), readiness(layoutService.getIfAvailable()));
    }

    /** 可指定 owner 的构造器，测试用（多个执行者共存时便于断言由谁完成）；不等待布局。 */
    ReplayRunner(ReplayJobStore store, ReplayService service, ReplayProperties props, Clock clock, String owner) {
        this(store, service, props, clock, owner, () -> true);
    }

    /** @param layoutReady 总线布局是否就绪；为 false 时 {@link #pollOnce()} 不认领 */
    ReplayRunner(ReplayJobStore store, ReplayService service, ReplayProperties props, Clock clock, String owner,
                 BooleanSupplier layoutReady) {
        this.store = store;
        this.service = service;
        this.props = props;
        this.clock = clock;
        this.owner = owner;
        this.layoutReady = layoutReady;
    }

    private static BooleanSupplier readiness(BusLayoutService service) {
        return service == null ? () -> true : service::layoutReady;
    }

    /**
     * 本进程的执行者标识 {@code <主机名>-<pid>-<随机 8 位>}：同一主机上的多个进程、同一进程重启前后都不相同，
     * 因此重启后的实例不会误以为自己仍持有旧租约。
     */
    public static String defaultOwner() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            host = System.getenv("COMPUTERNAME");
        }
        if (host == null || host.isBlank()) {
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                host = "unknown";
            }
        }
        if (host.length() > MAX_HOST_LENGTH) {
            host = host.substring(0, MAX_HOST_LENGTH);
        }
        String alphabet = "0123456789abcdefghijklmnopqrstuvwxyz";
        StringBuilder suffix = new StringBuilder(8);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < 8; i++) {
            suffix.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return host + "-" + ProcessHandle.current().pid() + "-" + suffix;
    }

    /** 本执行者的 owner 标识。 */
    String owner() {
        return owner;
    }

    /** 启动轮询线程（守护线程），首次认领在一个轮询间隔之后。幂等：已在运行时不重复启动。 */
    @Override
    public void start() {
        synchronized (lifecycle) {
            if (running) {
                return;
            }
            running = true;
            poller = new Thread(this::loop, "telemetry-replay-runner");
            poller.setDaemon(true);
            poller.start();
        }
        log.debug("Telemetry replay runner started: owner={} poll={} lease={} heartbeat={}", owner, props.poll(),
                props.lease(), props.heartbeat());
    }

    /**
     * 停止轮询与心跳，中断正在执行的任务但<b>不收尾</b>：任务保持 RUNNING，租约到期后由其他实例从断点续跑。
     * 最多等待轮询线程退出 5 秒。之后可再次 {@link #start()}。
     */
    @Override
    public void stop() {
        Thread t;
        synchronized (lifecycle) {
            if (!running) {
                return;
            }
            running = false;
            t = poller;
            poller = null;
        }
        Execution execution = current;
        if (execution != null) {
            execution.abort();
        }
        t.interrupt();
        try {
            t.join(STOP_JOIN_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.debug("Telemetry replay runner stopped: owner={}", owner);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * 轮询线程主循环：先等一个间隔再认领。任何失败都不能让线程退出（多为数据库暂时不可用），
     * 运行时异常记 WARN，Error 等记 ERROR（含堆栈），下一轮照常。
     */
    private void loop() {
        while (running) {
            try {
                Thread.sleep(props.poll().toMillis());
            } catch (InterruptedException e) {
                continue;
            }
            if (!running) {
                break;
            }
            try {
                pollOnce();
            } catch (RuntimeException e) {
                log.warn("Telemetry replay poll failed: {}", e.toString());
            } catch (Throwable e) {
                log.error("Telemetry replay poll failed unexpectedly, will retry next poll", e);
            }
        }
    }

    /**
     * 尝试认领一次（总线布局未就绪时不认领，返回 false）；认领到就在当前线程执行到结束（完成、失败、取消或失去租约），期间启动心跳续期。
     * 返回前清除执行期间可能留下的中断标志（来自中止），心跳线程已停止，不会再有新的中断。
     *
     * @return 是否认领到任务
     */
    boolean pollOnce() {
        if (!layoutReady.getAsBoolean()) {
            log.debug("Telemetry replay runner waiting for the bus layout before claiming");
            return false;
        }
        Optional<ReplayJob> claimed = store.claim(owner, clock.instant(), props.lease());
        if (claimed.isEmpty()) {
            return false;
        }
        ReplayJob job = claimed.get();
        log.info("Telemetry replay job claimed: id={} from={} to={} cursors={} owner={}", job.getId(), job.getFromMs(),
                job.getToMs(), job.cursorMap(), owner);
        Execution execution = new Execution(job.getId(), Thread.currentThread());
        current = execution;
        ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "telemetry-replay-heartbeat");
            t.setDaemon(true);
            return t;
        });
        long period = props.heartbeat().toMillis();
        heartbeat.scheduleWithFixedDelay(() -> heartbeat(execution), period, period, TimeUnit.MILLISECONDS);
        try {
            execute(job, execution);
        } finally {
            heartbeat.shutdownNow();
            execution.close();
            current = null;
            // 中止（心跳失败或停止）会中断本线程；这里清掉，免得轮询线程下一次 sleep 立刻被打断。停止由 running 标志决定。
            Thread.interrupted();
        }
        return true;
    }

    /** 心跳：续期成功即返回；续期返回 false（租约被他人取得或任务已结束）或出错时中止本次执行。 */
    private void heartbeat(Execution execution) {
        if (execution.aborted) {
            return;
        }
        try {
            if (store.renew(execution.jobId, owner, clock.instant(), props.lease())) {
                return;
            }
            log.warn("Telemetry replay lease lost: id={} owner={}, stopping without finishing", execution.jobId, owner);
        } catch (Throwable e) {
            log.warn("Telemetry replay lease renewal failed: id={} owner={}, stopping without finishing: {}",
                    execution.jobId, owner, e.toString());
        }
        execution.abort();
    }

    /**
     * 分批执行一个已认领的任务。终态只由持有者写入；中止或失去租约时直接返回、不收尾。
     * 任务记录本身读写失败时：可恢复（数据库暂时不可用）则不收尾、等租约到期后续跑，否则以固定文案置为 FAILED（不带 SQL）。
     */
    private void execute(ReplayJob job, Execution execution) {
        long id = job.getId();
        // 各流断点：旧任务（V21 之前）只有 cursor_id，视为旧单流的断点；写回时整体覆盖，已完成的流保持不变。
        Map<String, String> cursors = job.cursorMap();
        String endId = ReplayService.endId(job.getToMs());
        Totals totals = new Totals(job);
        try {
            for (String stream : service.replayStreamKeys()) {
                String last = cursors.get(stream);
                String startId = last == null ? ReplayService.startId(job.getFromMs()) : ReplayService.nextId(last);
                while (true) {
                    if (execution.aborted) {
                        abandon(id, "aborted");
                        return;
                    }
                    if (jobStore(() -> store.isCancelRequested(id))) {
                        finish(id, ReplayState.CANCELLED, null, totals);
                        return;
                    }
                    List<Delivery> batch = service.readBatch(stream, startId, endId);
                    if (batch.isEmpty()) {
                        break;
                    }
                    ReplayService.BatchCounts counts = service.replayBatch(batch);
                    String lastId = batch.getLast().id();
                    Map<String, String> next = new LinkedHashMap<>(cursors);
                    next.put(stream, lastId);
                    if (!jobStore(() -> store.saveProgress(id, owner, next, batch.size(), counts.written(),
                            counts.skipped(), counts.rejected()))) {
                        abandon(id, "lease lost while saving progress");
                        return;
                    }
                    cursors = next;
                    totals.add(batch.size(), counts);
                    log.debug("Telemetry replay job {} stream {} progressed to {} ({} entries)", id, stream, lastId,
                            batch.size());
                    startId = ReplayService.nextId(lastId);
                }
            }
            finish(id, ReplayState.SUCCEEDED, null, totals);
        } catch (ProcessingAbortedException e) {
            abandon(id, "interrupted");
        } catch (JobStoreException e) {
            if (execution.aborted || Backoff.isRecoverable(e.getCause())) {
                log.warn("Telemetry replay job {} store unavailable, leaving it for the next claim: {}", id,
                        e.getCause().toString());
                return;
            }
            log.warn("Telemetry replay job {} store failed: {}", id, e.getCause().toString());
            finishQuietly(id, ReplayState.FAILED, "任务记录读写失败，请查看服务端日志", totals);
        } catch (RuntimeException e) {
            if (execution.aborted) {
                abandon(id, "aborted: " + e);
                return;
            }
            finishQuietly(id, ReplayState.FAILED, e.getMessage() == null ? e.toString() : e.getMessage(), totals);
        } catch (Error e) {
            // OutOfMemoryError 等 Error 不能放过：否则任务一直 RUNNING，直到租约到期被别的实例接手、可能再次触发同样的错误。
            finishQuietly(id, ReplayState.FAILED, "重放线程异常终止：" + e, totals);
            log.error("Telemetry replay thread died", e);
            throw e;
        }
    }

    /** 调用任务表，把数据访问异常包装成 {@link JobStoreException}，与重放数据路径上的异常区分开。 */
    private static <T> T jobStore(Supplier<T> call) {
        try {
            return call.get();
        } catch (DataAccessException e) {
            throw new JobStoreException(e);
        }
    }

    /** 持有者收尾并记一行 INFO；已失去租约时只记 WARN。 */
    private void finish(long id, ReplayState state, String error, Totals totals) {
        boolean done = jobStore(() -> store.finish(id, owner, state, error, clock.instant()));
        if (!done) {
            log.warn("Telemetry replay job {} could not be finished as {}: lease lost", id, state);
            return;
        }
        if (state == ReplayState.FAILED) {
            log.info("Telemetry replay job failed: id={} scanned={} written={} skipped={} rejected={} reason={}",
                    id, totals.scanned, totals.written, totals.skipped, totals.rejected, error);
        } else {
            log.info("Telemetry replay job finished: id={} state={} scanned={} written={} skipped={} rejected={}",
                    id, state, totals.scanned, totals.written, totals.skipped, totals.rejected);
        }
    }

    /** 失败路径上的收尾：收尾本身出错只记 WARN（租约到期后由下一个认领者续跑），不掩盖原始异常。 */
    private void finishQuietly(long id, ReplayState state, String error, Totals totals) {
        try {
            finish(id, state, error, totals);
        } catch (RuntimeException e) {
            log.warn("Telemetry replay job {} could not be finished as {}: {}", id, state, e.toString());
        }
    }

    private void abandon(long id, String why) {
        log.info("Telemetry replay job {} left unfinished by {} ({}), another claim will resume it", id, owner, why);
    }

    /** 一次执行的中止标志与执行线程；关闭后不再中断该线程（线程已回到轮询循环）。 */
    private static final class Execution {
        final long jobId;
        final Thread worker;
        volatile boolean aborted;
        private boolean closed;

        Execution(long jobId, Thread worker) {
            this.jobId = jobId;
            this.worker = worker;
        }

        /** 置中止标志并中断执行线程，使其在退避等待或下一次检查时停止。 */
        synchronized void abort() {
            aborted = true;
            if (!closed) {
                worker.interrupt();
            }
        }

        synchronized void close() {
            closed = true;
        }
    }

    /** 任务的累计计数（认领时的已有值加上本次执行的增量），只用于日志。 */
    private static final class Totals {
        long scanned;
        long written;
        long skipped;
        long rejected;

        Totals(ReplayJob job) {
            scanned = nz(job.getScanned());
            written = nz(job.getWritten());
            skipped = nz(job.getSkipped());
            rejected = nz(job.getRejected());
        }

        void add(long batchSize, ReplayService.BatchCounts counts) {
            scanned += batchSize;
            written += counts.written();
            skipped += counts.skipped();
            rejected += counts.rejected();
        }

        private static long nz(Long v) {
            return v == null ? 0 : v;
        }
    }

    /** 任务表读写失败（区别于重放数据路径上的异常），cause 为原始的数据访问异常。 */
    private static final class JobStoreException extends RuntimeException {
        JobStoreException(DataAccessException cause) {
            super(cause);
        }
    }
}
