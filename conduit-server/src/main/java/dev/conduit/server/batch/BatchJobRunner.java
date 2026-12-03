package dev.conduit.server.batch;

import dev.conduit.server.replay.ReplayRunner;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.BatchJobClaimMapper;
import dev.conduit.server.tenant.system.BatchJobClaimMapper.HeldJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 批量任务执行器（V0.4-A3 spec 5）：每个 server 实例一个，自带守护线程，不启用全局 {@code @EnableScheduling}；与
 * {@link ReplayRunner} 同一套租约模式。
 * <ul>
 *   <li><b>认领</b>：每 {@code conduit.batch.poll}（默认 2 秒）经 {@code callAsSystemQuietly} 以带条件的 UPDATE 认领租约为空或已过期、
 *       仍需执行者的任务，先活跃任务（{@link BatchJobClaimMapper#claimActive}，RUNNING / PAUSED，同时持有不超过
 *       {@code max-jobs-per-instance}（50）个），再只需跟踪结果的终态任务（{@link BatchJobClaimMapper#claimTracking}，
 *       另计上限 {@code max-tracking-jobs-per-instance}（500）个，不占活跃名额）；两类各自每次最多 {@code claim-per-round}（4）个。
 *       认领记一行 INFO。</li>
 *   <li><b>心跳</b>：独立的定时任务每 {@code heartbeat}（10 秒）续期全部持有的任务（租约 30 秒）。续期失败（已被他人接手、
 *       租约已过期、任务已删除）立即停止持有该任务、不收尾，记 WARN。</li>
 *   <li><b>执行</b>：执行线程每 {@code tick}（1 秒）对每个持有的活跃任务调用一次 {@link BatchJobRound#run}，
 *       只需跟踪的终态任务每 {@code poll}（2 秒）才推进一轮（结果只需秒级可见，避免几百个跟踪任务每秒各打一轮数据库）；
 *       在任务的租户上下文中执行；轮内每次写入都核对租约（失去即停）。</li>
 *   <li><b>限速</b>：每轮前按本机持有的 RUNNING 任务重新分配令牌桶（{@link BatchRateLimiter}，同租户合计不超过
 *       {@code max-rate-per-tenant}，只按本机分配）。</li>
 *   <li><b>保留期</b>：每天一次 {@link BatchRetentionCleaner#purge}（启动后一个认领间隔即首次执行）。</li>
 * </ul>
 * <p>{@code conduit.batch.executor.enabled=false} 时不启动任何线程（测试配置默认关闭，执行器的集成测试显式打开或手动驱动）。
 * 正常停止时先停执行线程，执行线程退出后释放本实例持有的全部租约，其他实例可立即接手；进程崩溃时由租约过期（30 秒）兜底。
 * <p>租约时间取应用时钟，多台主机须时钟同步（与遥测重放相同的部署前提）。
 */
@Component
public class BatchJobRunner implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(BatchJobRunner.class);

    /** 保留期清理的间隔。 */
    static final long PURGE_INTERVAL_MILLIS = TimeUnit.DAYS.toMillis(1);
    /** 停止时等待执行线程退出的上限。 */
    private static final long STOP_JOIN_MILLIS = 10_000;

    private final BatchJobClaimMapper claims;
    private final BatchJobRound round;
    private final BatchRetentionCleaner retention;
    private final BatchProperties props;
    private final Clock clock;
    private final String owner;
    private final BatchRateLimiter limiter;
    /** 本实例持有的任务：id → 最近一次读到的租户、状态与速率。 */
    private final Map<Long, Held> held = new ConcurrentHashMap<>();

    private final Object lifecycle = new Object();
    private volatile boolean running;
    private ScheduledExecutorService timers;
    private Thread worker;

    @Autowired
    public BatchJobRunner(BatchJobClaimMapper claims, BatchJobRound round, BatchRetentionCleaner retention,
                          BatchProperties props, Clock clock) {
        this(claims, round, retention, props, clock, ReplayRunner.defaultOwner());
    }

    /** 可指定 owner 的构造器，测试用（多个执行者共存时便于断言由谁执行）。 */
    BatchJobRunner(BatchJobClaimMapper claims, BatchJobRound round, BatchRetentionCleaner retention,
                   BatchProperties props, Clock clock, String owner) {
        this.claims = claims;
        this.round = round;
        this.retention = retention;
        this.props = props;
        this.clock = clock;
        this.owner = owner;
        this.limiter = new BatchRateLimiter(props.maxRatePerTenant());
    }

    /** 持有的一个任务；状态与速率由每轮结果更新。 */
    static final class Held {
        final long id;
        final long tenantId;
        volatile BatchJobState state;
        volatile int rate;
        /** 上一轮开始的时刻（毫秒）；只需跟踪的终态任务据此按 poll 间隔推进。 */
        volatile long lastRoundMillis = Long.MIN_VALUE;

        Held(long id, long tenantId, BatchJobState state, int rate) {
            this.id = id;
            this.tenantId = tenantId;
            this.state = state;
            this.rate = rate;
        }

        /** 只需跟踪结果的终态任务（不计入活跃任务上限）。 */
        boolean tracking() {
            return state.terminal();
        }
    }

    /** 本执行者标识。 */
    String owner() {
        return owner;
    }

    /** 当前持有的任务 id（测试与诊断用）。 */
    List<Long> heldIds() {
        return new ArrayList<>(held.keySet());
    }

    /** 启动认领、心跳、保留期与执行线程；执行器关闭时什么也不做。幂等。 */
    @Override
    public void start() {
        if (!props.executor().enabled()) {
            log.debug("Batch job executor disabled by conduit.batch.executor.enabled=false");
            return;
        }
        synchronized (lifecycle) {
            if (running) {
                return;
            }
            running = true;
            timers = Executors.newScheduledThreadPool(2, r -> {
                Thread t = new Thread(r, "batch-job-lease");
                t.setDaemon(true);
                return t;
            });
            long poll = props.poll().toMillis();
            long heartbeat = props.heartbeat().toMillis();
            timers.scheduleWithFixedDelay(() -> quietly("claim", this::pollOnce), poll, poll, TimeUnit.MILLISECONDS);
            timers.scheduleWithFixedDelay(() -> quietly("heartbeat", this::heartbeatOnce), heartbeat, heartbeat,
                    TimeUnit.MILLISECONDS);
            timers.scheduleWithFixedDelay(() -> quietly("retention", () -> retention.purge(clock.instant())), poll,
                    PURGE_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
            worker = new Thread(this::loop, "batch-job-runner");
            worker.setDaemon(true);
            worker.start();
        }
        log.info("Batch job executor started: owner={} poll={} lease={} heartbeat={} tick={}", owner, props.poll(),
                props.lease(), props.heartbeat(), props.tick());
    }

    /**
     * 停止全部线程。执行线程在当前任务的一轮结束后退出（最多等 10 秒）；退出后释放本实例持有的全部租约，
     * 其他实例下一次认领即可接手。执行线程未能按时退出时不释放（交给租约过期），以免与仍在进行的写入交错。
     */
    @Override
    public void stop() {
        Thread t;
        synchronized (lifecycle) {
            if (!running) {
                return;
            }
            running = false;
            timers.shutdownNow();
            t = worker;
            worker = null;
        }
        t.interrupt();
        try {
            t.join(STOP_JOIN_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!t.isAlive()) {
            releaseAll();
        }
        log.info("Batch job executor stopped: owner={}", owner);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** 执行线程主循环：每个 tick 一轮。任何失败都不能让线程退出。 */
    private void loop() {
        while (running) {
            try {
                Thread.sleep(props.tick().toMillis());
            } catch (InterruptedException e) {
                if (!running) {
                    break;
                }
                continue;
            }
            quietly("round", this::roundOnce);
        }
    }

    /**
     * 认领一次：先认领活跃任务（持有的活跃任务未达 {@code max-jobs-per-instance} 时），再认领只需跟踪的终态任务
     * （持有的跟踪任务未达 {@code max-tracking-jobs-per-instance} 时）；每类至多 {@code claim-per-round} 个。
     * 跟踪任务不占活跃名额：几十个仍在跟踪结果的终态任务不会挡住新的 RUNNING 任务。新认领的加入持有集合。
     *
     * @return 新认领的任务数
     */
    int pollOnce() {
        long tracking = held.values().stream().filter(Held::tracking).count();
        int activeRoom = (int) Math.max(0, props.maxJobsPerInstance() - (held.size() - tracking));
        int trackingRoom = (int) Math.max(0, props.maxTrackingJobsPerInstance() - tracking);
        if (activeRoom == 0 && trackingRoom == 0) {
            return 0;
        }
        Instant now = clock.instant();
        OffsetDateTime at = odt(now);
        OffsetDateTime until = odt(now.plus(props.lease()));
        List<HeldJob> mine = TenantContext.callAsSystemQuietly("batch-claim", () -> {
            if (activeRoom > 0) {
                claims.claimActive(owner, at, until, Math.min(activeRoom, props.claimPerRound()));
            }
            if (trackingRoom > 0) {
                claims.claimTracking(owner, at, until, Math.min(trackingRoom, props.claimPerRound()));
            }
            return claims.heldBy(owner, at);
        });
        int added = 0;
        for (HeldJob h : mine) {
            Held entry = new Held(h.id(), h.tenantId(), BatchJobState.valueOf(h.state()), h.rate());
            if (held.putIfAbsent(h.id(), entry) == null) {
                added++;
                log.info("Batch job claimed: id={} tenant={} state={} owner={}", h.id(), h.tenantId(), h.state(), owner);
            }
        }
        return added;
    }

    /**
     * 续期一次：逐个续期持有的任务，续期失败的立即停止持有（不收尾）。
     *
     * @return 失去租约的任务数
     */
    int heartbeatOnce() {
        int lost = 0;
        for (Held h : List.copyOf(held.values())) {
            Instant now = clock.instant();
            int n;
            try {
                n = TenantContext.callAsSystemQuietly("batch-heartbeat",
                        () -> claims.renew(h.id, owner, odt(now), odt(now.plus(props.lease()))));
            } catch (RuntimeException e) {
                log.warn("Batch job lease renewal failed: id={} owner={}: {}", h.id, owner, e.toString());
                continue;
            }
            if (n != 1) {
                held.remove(h.id);
                lost++;
                log.warn("Batch job lease lost: id={} tenant={} owner={}, stopping without finishing", h.id, h.tenantId,
                        owner);
            }
        }
        return lost;
    }

    /**
     * 对每个持有的任务执行一轮。先按本机 RUNNING 任务重新分配限速，再逐个执行；只需跟踪的终态任务距上一轮不足
     * {@code poll} 时跳过。单个任务的失败不影响其他任务。
     *
     * @return 本轮执行的任务数
     */
    int roundOnce() {
        long nowMillis = clock.millis();
        long trackingInterval = props.poll().toMillis();
        limiter.allocate(held.values().stream().filter(h -> h.state == BatchJobState.RUNNING)
                .map(h -> new BatchRateLimiter.Demand(h.id, h.tenantId, h.rate)).toList(), nowMillis);
        int ran = 0;
        for (Held h : List.copyOf(held.values())) {
            if (!held.containsKey(h.id)) {
                continue;
            }
            if (h.tracking() && h.lastRoundMillis != Long.MIN_VALUE && nowMillis - h.lastRoundMillis < trackingInterval) {
                continue;
            }
            h.lastRoundMillis = nowMillis;
            try {
                BatchJobRound.Outcome outcome = round.run(h.id, h.tenantId, owner, limiter);
                ran++;
                switch (outcome.disposition()) {
                    case KEEP -> {
                        BatchJobState before = h.state;
                        h.state = outcome.state();
                        h.rate = outcome.rate();
                        if (before != BatchJobState.RUNNING && h.state == BatchJobState.RUNNING) {
                            // 刚变为 RUNNING（如人工继续）：立即纳入限速分配，不必等下一轮
                            limiter.allocate(held.values().stream().filter(x -> x.state == BatchJobState.RUNNING)
                                    .map(x -> new BatchRateLimiter.Demand(x.id, x.tenantId, x.rate)).toList(),
                                    clock.millis());
                        }
                    }
                    case RELEASED, LOST -> held.remove(h.id);
                }
            } catch (RuntimeException e) {
                log.warn("Batch job round failed: id={} tenant={}: {}", h.id, h.tenantId, e.toString());
            }
        }
        return ran;
    }

    /** 释放本实例持有的全部租约（正常停止时）。 */
    private void releaseAll() {
        for (Held h : List.copyOf(held.values())) {
            try {
                TenantContext.runAs(h.tenantId, () -> round.release(h.id, owner));
            } catch (RuntimeException e) {
                log.debug("Batch job {} lease release on stop failed: {}", h.id, e.toString());
            }
            held.remove(h.id);
        }
    }

    private void quietly(String what, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("Batch job executor {} failed: {}", what, e.toString());
        } catch (Throwable e) {
            log.error("Batch job executor {} failed unexpectedly, will retry", what, e);
        }
    }

    private static OffsetDateTime odt(Instant i) {
        return OffsetDateTime.ofInstant(i, ZoneOffset.UTC);
    }
}
