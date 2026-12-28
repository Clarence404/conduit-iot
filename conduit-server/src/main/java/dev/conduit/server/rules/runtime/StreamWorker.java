package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.BusSlots;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.data.redis.connection.stream.MapRecord;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 一条持有的上行流的处理线程（spec 6.1～6.5），每条流一个虚拟线程，由 {@link StreamWorkerManager} 启停。
 *
 * <p>一次「会话」：
 * <ol>
 *   <li>就绪：上一 epoch ≥ 1 且本流属于当前 epoch 时，每 {@code poll} 检查一次本流全部槽是否都已交接到本 epoch
 *       （{@link CheckpointStore#slotsReady}），之前不读、不缓存新流的消息，期间计入 {@code handoff.waiting}。
 *       epoch 0（旧单流）从不处理；不在布局中的流直接退出。</li>
 *   <li>恢复：{@link CheckpointStore#load} 存档与全部槽；已交接的旧流立即释放租约退出；没有存档从 {@code 0-0} 读；
 *       存档位置之后有条目被裁剪（{@code max-deleted-entry-id} 大于存档位置）记 ERROR 与 {@code gap}，从流首继续。</li>
 *   <li>循环：{@code XREAD COUNT batch}（不阻塞，读到空短暂休眠）→ 解码 → 每条只应用到已应用位置小于该 id 的槽 →
 *       本流全部槽在内存中把已应用位置推到本批末尾（这段消息里没有它们的设备）→ 触发到期定时器 → 满
 *       {@code checkpoint-interval} 或 {@code checkpoint-messages} 存档（空闲时也按间隔存档，刷新积压与存档时间）。</li>
 *   <li>旧 epoch 的流：读到封口（{@code isSealed}）后取当时的流尾，读到流尾即交接（{@link CheckpointStore#handOver}），
 *       通知分配器释放、INFO 一行后退出；流尾之后的迟到条目不处理（由布局服务计 {@code late_epoch}）。</li>
 * </ol>
 *
 * <p>租约：每批读取与每次存档之前确认本实例仍以该租约号持有本流（{@link LeaseView#holds}，分配器的本地视图，可能未收到
 * {@code lost} 就已不再持有），不再持有即停止、丢弃内存状态、不写存档。数据库栅栏（存档与副作用事务里的
 * {@code lockAndCheck}）是最终保障，栅栏失败同样停止。
 *
 * <p>其他错误（Redis / 数据库不可用、副作用写库失败）：丢弃内存状态、不写存档，按 1 秒起翻倍、最多 30 秒退避后从存档重新开始
 * （等同于自己接手自己）；副作用事务的任何失败都以 {@link SideEffectFailedException} 走这条路，副作用不会丢。
 * 处理器代码（副作用动作之外）抛出的异常是确定性的（重放还会失败），只跳过这一条消息或这一个定时器（ERROR 每分钟最多一条，
 * 计 {@code skipped{reason=PROCESSOR_ERROR}}），不让一条消息永久卡住整条流。每次存档时也做截断检查（处理中积压超过 MAXLEN）。停止：{@code lost} 时立即退出不写存档；正常停止时处理完当前批、尝试最后一次（带栅栏的）存档再退出。
 */
final class StreamWorker implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(StreamWorker.class);

    private static final long BACKOFF_MIN_MILLIS = 1_000;
    private static final long BACKOFF_MAX_MILLIS = 30_000;
    private static final long WARN_INTERVAL_MILLIS = 60_000;
    /** 处理器抛出非基础设施异常时的跳过原因（指标标签）。 */
    static final String PROCESSOR_ERROR = "PROCESSOR_ERROR";
    /** 一轮里一个槽最多容忍的定时器回调错误数。 */
    static final int MAX_TIMER_ERRORS_PER_ROUND = 100;

    /** 本实例对流租约的视图。 */
    interface LeaseView {
        /** 本实例当前是否仍以该租约号持有该流（本地视图，不访问数据库）。 */
        boolean holds(StreamRef ref, long token);

        /** 交接完成后释放该流（租约行已在交接事务中释放，这里只更新分配器的持有表）。 */
        void release(StreamRef ref);

        /**
         * 处理线程自行退出（不是被要求停止）时上报：分配器须放弃这份租约并重新认领，
         * 否则租约会一直续下去却没有线程在处理。不阻塞；已不以该租约号持有时无操作。
         */
        default void abandon(StreamRef ref, long token) {
        }
    }

    /**
     * 处理线程的依赖与参数。
     *
     * @param layout   当前总线布局
     * @param sealed   指定 epoch 的流是否已封口
     * @param clock    服务器时钟（毫秒），用于定时器到期与存档间隔
     * @param idleWait 读到空时的休眠时长
     * @param tap      随存档提交的旁路（数据转发）
     */
    record Context(RuleRuntimeProperties props, StreamReader reader, RuntimeDecoder decoder, CheckpointStore store,
                   ProcessorRegistry registry, Supplier<Optional<BusLayout>> layout, LongPredicate sealed,
                   LeaseView leases, RuleRuntimeMetrics metrics, LongSupplier clock, Duration idleWait, CheckpointTap tap) {

        /** 没有旁路。 */
        Context(RuleRuntimeProperties props, StreamReader reader, RuntimeDecoder decoder, CheckpointStore store,
                ProcessorRegistry registry, Supplier<Optional<BusLayout>> layout, LongPredicate sealed,
                LeaseView leases, RuleRuntimeMetrics metrics, LongSupplier clock, Duration idleWait) {
            this(props, reader, decoder, store, registry, layout, sealed, leases, metrics, clock, idleWait,
                    CheckpointTap.NONE);
        }
    }

    /** 会话的结局。 */
    private enum Outcome { EXIT, RESTART }

    private final StreamRef ref;
    private final long token;
    private final Context ctx;
    private final String key;
    private final Runnable onExit;
    /**
     * 等待与唤醒用 ReentrantLock + Condition，不用 synchronized + Object.wait：处理线程是虚拟线程，
     * JDK 21 上在 synchronized 块里 wait 会钉住载体线程，流多（S 最多 1024、切换期间再加旧流）时空闲的处理线程
     * 会占满调度器，入库流水线的虚拟线程随之停摆。Condition.await 会让虚拟线程卸载。
     */
    private final ReentrantLock signalLock = new ReentrantLock();
    private final Condition signal = signalLock.newCondition();
    private volatile boolean stopRequested;
    private volatile boolean discard;
    private volatile boolean finished;

    // ---- 会话内的状态，只由本线程访问
    private Map<Integer, SlotState> slots;
    private SlotEngine engine;
    private CheckpointTap.Session tap;
    private String position;
    private int streams;
    private long lastCheckpointAt;
    private long messagesSinceCheckpoint;
    private String sealTail;
    private long lastSealCheckAt;
    private long backoffMillis = BACKOFF_MIN_MILLIS;
    private long lastWarnAt;
    private long lastProcessorErrorAt;
    /** 最近一次做截断检查时的读取位置；位置不变时不重复检查（避免同一次截断重复计数）。 */
    private String gapCheckedAt;
    private RuleRuntimeMetrics.StreamGauges gauges;

    /**
     * @param onExit 线程结束时回调（管理器据此移出登记）
     */
    StreamWorker(StreamRef ref, long token, Context ctx, Runnable onExit) {
        this.ref = ref;
        this.token = token;
        this.ctx = ctx;
        this.key = BusLayout.key(ref.epoch(), ref.index());
        this.onExit = onExit;
    }

    StreamRef ref() {
        return ref;
    }

    long token() {
        return token;
    }

    /** 线程是否已结束。 */
    boolean finished() {
        return finished;
    }

    /**
     * 请求停止。
     *
     * @param discardState true：立即放弃（不再持有），不写存档；false：处理完当前批、尝试最后一次存档后退出
     */
    void requestStop(boolean discardState) {
        if (discardState) {
            discard = true;
        }
        stopRequested = true;
        signalLock.lock();
        try {
            signal.signalAll();
        } finally {
            signalLock.unlock();
        }
    }

    @Override
    public void run() {
        gauges = ctx.metrics().register(ref, ctx.store().owner());
        try {
            while (!stopRequested) {
                try {
                    if (runSession() == Outcome.EXIT) {
                        break;
                    }
                } catch (LeaseLostException e) {
                    log.warn("Rule stream {}:{} stopped: no longer holds lease token {} (expired, or taken over by another instance)",
                            ref.epoch(), ref.index(), token);
                    break;
                } catch (Throwable t) {
                    dropState();
                    warnThrottled("Rule stream {}:{} processing failed, restarting from checkpoint in {} ms: {}",
                            ref.epoch(), ref.index(), backoffMillis, t.toString());
                    pause(backoffMillis);
                    backoffMillis = Math.min(backoffMillis * 2, BACKOFF_MAX_MILLIS);
                }
            }
        } finally {
            dropState();
            ctx.metrics().unregister(gauges);
            finished = true;
            if (!stopRequested) {
                ctx.leases().abandon(ref, token);
            }
            if (onExit != null) {
                onExit.run();
            }
        }
    }

    /** 一次会话：就绪 → 恢复 → 循环处理，直到停止、失去租约、交接完成（EXIT）。 */
    private Outcome runSession() {
        if (!awaitReady()) {
            return Outcome.EXIT;
        }
        CheckpointStore.Loaded loaded = ctx.store().load(ref, streams);
        if (loaded.handedOver()) {
            log.info("Rule stream {}:{} was already handed over to the next epoch, releasing it", ref.epoch(), ref.index());
            ctx.leases().release(ref);
            return Outcome.EXIT;
        }
        slots = loaded.slots();
        tap = ctx.tap().open();
        engine = new SlotEngine(ctx.registry(), ctx.store().effects(ref, token, ctx.metrics()));
        position = loaded.resumeId() == null ? StreamIds.ZERO : loaded.resumeId();
        StreamReader.Info info = ctx.reader().info(key);
        gapCheckedAt = null;
        checkGap(info);
        lastCheckpointAt = ctx.clock().getAsLong();
        messagesSinceCheckpoint = 0;
        sealTail = null;
        lastSealCheckAt = 0;
        gauges.lag(info.lagMs(position), info.windowMs());
        gauges.state(nonEmptySlots(), stateBytes());
        log.info("Rule stream {}:{} processing from {} (token {}, {} slots)", ref.epoch(), ref.index(), position,
                token, slots.size());

        while (true) {
            if (stopRequested) {
                if (!discard) {
                    finalCheckpoint();
                }
                return Outcome.EXIT;
            }
            if (!ctx.leases().holds(ref, token)) {
                log.info("Rule stream {}:{} no longer held with token {}, discarding in-memory state",
                        ref.epoch(), ref.index(), token);
                return Outcome.EXIT;
            }
            Role role = role();
            if (role == Role.GONE) {
                return Outcome.EXIT;
            }
            if (role == Role.OLD && readyToHandOver()) {
                handOver();
                return Outcome.EXIT;
            }
            List<MapRecord<String, String, String>> records = ctx.reader().read(key, position, ctx.props().batch());
            if (sealTail != null) {
                records = upTo(records, sealTail);
                if (records.isEmpty() && StreamIds.compare(position, sealTail) < 0) {
                    // 位置之后、流尾之前已没有可读条目（被裁剪）：视为已读到流尾
                    position = sealTail;
                }
            }
            if (!records.isEmpty()) {
                process(records);
            }
            // 只在追上流尾（本批不满，含读空）时才触发定时器：落后时按数据 ts 推进的状态尚未到位，提前触发会基于过期状态
            if (records.size() < ctx.props().batch()) {
                fireTimers();
            }
            maybeCheckpoint();
            if (records.isEmpty()) {
                pause(ctx.idleWait().toMillis());
            }
        }
    }

    /** 本流相对当前布局的角色。 */
    private enum Role { CURRENT, OLD, GONE }

    private Role role() {
        Optional<BusLayout> opt = ctx.layout().get();
        if (opt.isEmpty()) {
            return Role.CURRENT;
        }
        BusLayout l = opt.get();
        if (l.epoch() == ref.epoch()) {
            return Role.CURRENT;
        }
        if (l.prevEpoch() != null && l.prevEpoch() == ref.epoch() && l.epoch() > ref.epoch()) {
            return Role.OLD;
        }
        log.info("Rule stream {}:{} is no longer part of bus layout epoch {}, stopping", ref.epoch(), ref.index(),
                l.epoch());
        return Role.GONE;
    }

    /**
     * 等待就绪并确定本流所在 epoch 的流数。
     *
     * @return false 表示应退出（停止、失去租约、epoch 0、不在布局中）
     */
    private boolean awaitReady() {
        if (ref.epoch() < 1) {
            log.warn("Rule stream {}:{} belongs to epoch 0 (legacy single stream), which is never processed",
                    ref.epoch(), ref.index());
            return false;
        }
        boolean waiting = false;
        try {
            while (true) {
                if (stopRequested || !ctx.leases().holds(ref, token)) {
                    return false;
                }
                Optional<BusLayout> opt = ctx.layout().get();
                if (opt.isEmpty()) {
                    pause(ctx.props().poll().toMillis());
                    continue;
                }
                BusLayout l = opt.get();
                if (l.epoch() == ref.epoch()) {
                    streams = l.streams();
                } else if (l.prevEpoch() != null && l.prevEpoch() == ref.epoch() && l.prevStreams() != null) {
                    streams = l.prevStreams();
                } else {
                    log.info("Rule stream {}:{} is not part of bus layout epoch {}, not processing it",
                            ref.epoch(), ref.index(), l.epoch());
                    return false;
                }
                boolean mustWait = l.epoch() == ref.epoch() && l.prevEpoch() != null && l.prevEpoch() >= 1
                        && !ctx.store().slotsReady(ref.epoch(), ref.index(), streams);
                if (!mustWait) {
                    if (waiting) {
                        log.info("Rule stream {}:{} slots handed over from epoch {}, starting to read",
                                ref.epoch(), ref.index(), l.prevEpoch());
                    }
                    return true;
                }
                if (!waiting) {
                    waiting = true;
                    ctx.metrics().waiting(1);
                    log.info("Rule stream {}:{} waiting for epoch {} to hand over its slots", ref.epoch(),
                            ref.index(), l.prevEpoch());
                }
                pause(ctx.props().poll().toMillis());
            }
        } finally {
            if (waiting) {
                ctx.metrics().waiting(-1);
            }
        }
    }

    /**
     * 旧 epoch 的流是否可以交接：封口后（每 {@code poll} 最多查一次）记下当时的流尾，读到流尾即可。
     */
    private boolean readyToHandOver() {
        long now = ctx.clock().getAsLong();
        if (sealTail == null && now - lastSealCheckAt >= ctx.props().poll().toMillis()) {
            lastSealCheckAt = now;
            if (ctx.sealed().test(ref.epoch())) {
                StreamReader.Info info = ctx.reader().info(key);
                sealTail = info.exists() ? info.lastGenerated() : StreamIds.ZERO;
                log.info("Rule stream {}:{} sealed, reading up to {} before handing over", ref.epoch(), ref.index(),
                        sealTail);
            }
        }
        return sealTail != null && StreamIds.compare(position, sealTail) >= 0;
    }

    /** 只保留 id 不大于 limit 的条目（流尾之后是封口后的迟到写入，规则不处理）。 */
    private static List<MapRecord<String, String, String>> upTo(List<MapRecord<String, String, String>> records,
                                                                 String limit) {
        List<MapRecord<String, String, String>> out = new ArrayList<>(records.size());
        for (MapRecord<String, String, String> r : records) {
            if (StreamIds.compare(r.getId().getValue(), limit) > 0) {
                break;
            }
            out.add(r);
        }
        return out;
    }

    /** 解码并应用一批：每条只应用到已应用位置小于该 id 的槽；之后本流全部槽推进到本批末尾。 */
    private void process(List<MapRecord<String, String, String>> records) {
        for (RuntimeDecoder.DecodedOrSkip d : ctx.decoder().decode(records)) {
            if (d.event() == null) {
                continue;
            }
            SlotState st = slots.get(BusSlots.slotOf(d.event().deviceKey()));
            if (st == null) {
                log.debug("Rule stream {} entry {} belongs to a slot outside this stream, ignored", key, d.id());
                continue;
            }
            if (st.appliedId() != null && StreamIds.compare(st.appliedId(), d.id()) >= 0) {
                continue;
            }
            tap.accept(d.event());
            try {
                engine.apply(st, d.event());
            } catch (RuntimeException e) {
                rethrowIfInfrastructure(e);
                // 处理器自身的错误是确定性的（重放同一条还会失败）：跳过这一条，不让一条消息永久卡住整条流
                st.appliedId(d.id());
                st.markDirty();
                ctx.metrics().skipped(PROCESSOR_ERROR);
                processorError("entry " + d.id() + " (deviceKey=" + d.deviceKey() + ")", e);
            }
        }
        String end = records.get(records.size() - 1).getId().getValue();
        for (SlotState st : slots.values()) {
            if (st.appliedId() == null || StreamIds.compare(st.appliedId(), end) < 0) {
                st.appliedId(end);
            }
        }
        position = end;
        messagesSinceCheckpoint += records.size();
    }

    /**
     * 触发全部槽中已到期的定时器（服务器时间 ≥ fireAt）。处理器在 onTimer 中的缺陷按定时器跳过：
     * 出错的定时器在回调前已从槽中取出，槽标脏后存档里也不再有它，不会每次恢复都再触发；
     * 基础设施错误（副作用失败、栅栏、数据库）照常上抛、从存档重放。一轮里一个槽最多容忍
     * {@value #MAX_TIMER_ERRORS_PER_ROUND} 次错误（防止回调反复登记已到期的定时器再出错），余下的下一轮再触发。
     */
    private void fireTimers() {
        long orphansBefore = engine.orphanTimers();
        try {
            fireTimersInSlots();
        } finally {
            ctx.metrics().timersOrphaned(engine.orphanTimers() - orphansBefore);
        }
    }

    private void fireTimersInSlots() {
        long now = ctx.clock().getAsLong();
        for (SlotState st : slots.values()) {
            int errors = 0;
            while (true) {
                try {
                    engine.fireDue(st, now);
                    break;
                } catch (RuntimeException e) {
                    rethrowIfInfrastructure(e);
                    st.markDirty();
                    ctx.metrics().skipped(PROCESSOR_ERROR);
                    processorError("timer in slot " + st.slot(), e);
                    if (++errors >= MAX_TIMER_ERRORS_PER_ROUND) {
                        break;
                    }
                }
            }
        }
    }

    /**
     * cause 链上任何位置有基础设施或租约错误（须从存档重放或放弃流）时上抛，否则返回、由调用方按处理器缺陷跳过。
     * 处理器代码可能捕获副作用失败再包装抛出，所以沿 cause 链查找（防成环）。链上的 {@link LeaseLostException}
     * 解包后抛出，让 {@link #run} 直接放弃本流；其余原样抛出，从存档重放。
     * 副作用事务里的任何失败都已包装为 {@link SideEffectFailedException}。
     */
    private static void rethrowIfInfrastructure(RuntimeException e) {
        Throwable found = ExceptionChains.find(e, LeaseLostException.class, SideEffectFailedException.class,
                DataAccessException.class, TransactionException.class);
        if (found instanceof LeaseLostException lost) {
            throw lost;
        }
        if (found != null) {
            throw e;
        }
    }

    private void maybeCheckpoint() {
        long now = ctx.clock().getAsLong();
        if (now - lastCheckpointAt >= ctx.props().checkpointInterval().toMillis()
                || messagesSinceCheckpoint >= ctx.props().checkpointMessages() || tap.full()) {
            checkpoint();
        }
    }

    /**
     * 存档：先确认仍持有，再在一个带栅栏的事务里写有变化的槽与流存档。
     *
     * @throws LeaseLostException 已不再持有或栅栏不符
     */
    private void checkpoint() {
        if (!ctx.leases().holds(ref, token)) {
            throw new LeaseLostException(ref, token);
        }
        StreamReader.Info info = ctx.reader().info(key);
        checkGap(info);
        String resume = resumeId();
        List<SlotState> dirty = slots.values().stream().filter(SlotState::dirty).toList();
        long lag = info.lagMs(position);
        long window = info.windowMs();
        Timer.Sample sample = Timer.start();
        boolean ok = ctx.store().save(ref, token, resume, dirty,
                new CheckpointStore.Metrics(lag, window, this::stateBytes), tap.prepare());
        sample.stop(ctx.metrics().checkpointDuration());
        if (!ok) {
            throw new LeaseLostException(ref, token);
        }
        tap.clear();
        dirty.forEach(SlotState::markClean);
        long now = ctx.clock().getAsLong();
        lastCheckpointAt = now;
        messagesSinceCheckpoint = 0;
        backoffMillis = BACKOFF_MIN_MILLIS;
        gauges.lag(lag, window);
        gauges.checkpointed(now, nonEmptySlots(), stateBytes());
        log.debug("Rule stream {} checkpointed at {} ({} dirty slots, lag {} ms)", key, resume, dirty.size(), lag);
    }

    /**
     * 截断检查：读取位置之后有条目未读就被裁剪时记 ERROR 与 {@code gap}（之后的读取自然从最早的条目继续）。
     * 同一读取位置只检查一次。
     */
    private void checkGap(StreamReader.Info info) {
        if (position.equals(gapCheckedAt)) {
            return;
        }
        gapCheckedAt = position;
        if (info.truncatedAfter(position)) {
            log.error("Rule stream {} was trimmed past position {} before being read (oldest entry now {}), "
                    + "continuing from the oldest entry; the trimmed entries are invisible to rules",
                    key, position, info.firstId());
            ctx.metrics().gap(key);
        }
    }

    /** 记录一次处理器错误：ERROR 每分钟最多一条（带堆栈），其余 DEBUG。 */
    private void processorError(String what, RuntimeException e) {
        long now = System.currentTimeMillis();
        if (now - lastProcessorErrorAt >= WARN_INTERVAL_MILLIS) {
            lastProcessorErrorAt = now;
            log.error("Rule processor failed on stream {} at {}, skipped", key, what, e);
        } else {
            log.debug("Rule processor failed on stream {} at {}: {}", key, what, e.toString());
        }
    }

    /** 正常停止时的最后一次存档；失败只记 WARN（下一个持有者从上一次存档重放）。 */
    private void finalCheckpoint() {
        try {
            checkpoint();
            log.info("Rule stream {}:{} stopped after a final checkpoint at {}", ref.epoch(), ref.index(), position);
        } catch (RuntimeException e) {
            log.warn("Rule stream {}:{} final checkpoint failed on stop (the next holder replays from the previous one): {}",
                    ref.epoch(), ref.index(), e.toString());
        }
    }

    /** 交接给新 epoch，成功后通知分配器释放。 */
    private void handOver() {
        if (!ctx.leases().holds(ref, token)) {
            throw new LeaseLostException(ref, token);
        }
        long newEpoch = ctx.layout().get().map(BusLayout::epoch).orElse(ref.epoch() + 1);
        if (!ctx.store().handOver(ref, token, position, slots.values(), newEpoch, tap.prepare())) {
            throw new LeaseLostException(ref, token);
        }
        ctx.leases().release(ref);
        log.info("Rule stream {}:{} handed over {} slots to epoch {} at {}", ref.epoch(), ref.index(), slots.size(),
                newEpoch, position);
    }

    /** 恢复位置：本流全部槽已应用位置的最小值（没有应用过的槽视为在当前读取位置）。 */
    private String resumeId() {
        String r = position;
        for (SlotState st : slots.values()) {
            if (st.appliedId() != null) {
                r = StreamIds.min(r, st.appliedId());
            }
        }
        return r;
    }

    private int nonEmptySlots() {
        int n = 0;
        for (SlotState st : slots.values()) {
            if (!st.isEmpty()) {
                n++;
            }
        }
        return n;
    }

    private long stateBytes() {
        long total = 0;
        for (SlotState st : slots.values()) {
            total += st.encodedSize();
        }
        return total;
    }

    private void dropState() {
        if (tap != null) {
            tap.clear();
            tap = null;
        }
        slots = null;
        engine = null;
    }

    /** 可被 {@link #requestStop} 唤醒的等待。 */
    private void pause(long millis) {
        if (millis <= 0) {
            return;
        }
        signalLock.lock();
        try {
            if (stopRequested) {
                return;
            }
            signal.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stopRequested = true;
            discard = true;
        } finally {
            signalLock.unlock();
        }
    }

    private void warnThrottled(String message, Object... args) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt >= WARN_INTERVAL_MILLIS) {
            lastWarnAt = now;
            log.warn(message, args);
        } else {
            log.debug(message, args);
        }
    }
}
