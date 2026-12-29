package dev.conduit.server.bus;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.BusLayoutHolder;
import dev.conduit.common.bus.BusLayoutStore;
import dev.conduit.common.bus.MessageBusProperties;
import dev.conduit.common.redis.LuaScripts;
import dev.conduit.server.pipeline.PipelineProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * server 侧的上行总线布局服务（V0.5-A spec 3.1、3.3、4、8、9），自带一个守护线程（SmartLifecycle），每 {@code interval}（2 秒）一轮：
 * <ol>
 *   <li>没有布局时原子初始化：旧单流存在或有存活的 transport 成员即视为升级（写 {@code prevEpoch=0}），否则为全新安装；
 *       失败 WARN（每 10 分钟最多一条）、下一轮重试。</li>
 *   <li>把读到的布局交给本进程的 {@link BusLayoutHolder}，入库流水线的读取随之覆盖新流（server 不上报「已切换」，也不是 transport 成员）。</li>
 *   <li>有上一 epoch 且未封口：全部存活 transport 都已切换、且距切换时刻（Redis 时钟）超过 {@code seal-grace} 时封口；没有存活实例也要等满 grace。</li>
 *   <li>已封口、上一 epoch ≥ 1：已交接的旧流若在存档位置之后仍有条目，按迟到写入计数（{@code late_epoch}）并 WARN。</li>
 *   <li>已封口且超过 {@code prev-retention}（Redis 时钟）、旧流在入库消费组中已全部确认、上一 epoch ≥ 1 时（有存活的规则运行时成员才检查）
 *       旧流全部已交接：先清 {@code prevEpoch}，再删旧流；仍有待确认时不删、WARN。</li>
 * </ol>
 * 每 {@code lag-interval}（10 秒）另采集入库积压仪表 {@code conduit.pipeline.lag{stream}}（XINFO GROUPS 的 lag）。
 * <p>
 * 多实例：每个 server 都运行本服务，初始化、封口、清除上一布局都是 store 中的原子操作（Lua / SETNX），删除流幂等，
 * 任何一步都不假定只有自己在执行。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.bus.layout", name = "enabled", havingValue = "true", matchIfMissing = true)
public class BusLayoutService implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(BusLayoutService.class);

    /** 入库积压仪表名（标签 stream）。 */
    static final String PIPELINE_LAG = "conduit.pipeline.lag";
    /** 旧 epoch 封口后的迟到条目计数（标签 stream）。 */
    static final String LATE_EPOCH = "conduit.rules.runtime.late_epoch";
    private static final long WARN_INTERVAL_MILLIS = 600_000;
    /** 每轮每条旧流最多统计的迟到条目数，余下的下一轮从最后一条继续。 */
    private static final int LATE_SCAN_LIMIT = 10_000;
    /** 删除旧流后继续补删「被过期布局重建出来的空旧流」的时长：覆盖其他实例刷新布局的间隔（2 秒）的数倍。 */
    private static final long REDELETE_WINDOW_MILLIS = 10_000;

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> GROUP_INFO = LuaScripts.load("redis/bus-stream-group-info.lua", List.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> LATE_ENTRIES = LuaScripts.load("redis/bus-late-entries.lua", List.class);
    private static final RedisScript<Long> DELETE_IF_EMPTY = LuaScripts.load("redis/bus-delete-if-empty.lua", Long.class);

    /**
     * 布局与切换状态的快照（平台页与运行时使用）。
     *
     * @param layout           当前布局；尚未读到为 null
     * @param sealedAt         上一 epoch 的封口时刻（Redis 毫秒）；没有上一 epoch 或未封口为 null
     * @param prevDeleteAfter  旧流最早可删除的时刻（封口 + prev-retention）；未封口为 null
     * @param lateEpochEntries 本进程自启动以来记录的迟到条目数
     */
    public record LayoutState(BusLayout layout, Long sealedAt, Long prevDeleteAfter, long lateEpochEntries) {
    }

    /** 一条流在入库消费组中的状态（见 bus-stream-group-info.lua）。lag 为 -1 表示 Redis 无法计算。 */
    record GroupInfo(boolean exists, boolean groupFound, long pending, long lag, String lastDelivered,
                     String lastGenerated) {

        /** 是否已全部确认：流不存在；或组内无待确认且没有未读条目（lag 未知时比较组位置与流尾）；或从未写入过的空流。 */
        boolean drained() {
            if (!exists) {
                return true;
            }
            if (!groupFound) {
                return compareIds(lastGenerated, "0-0") <= 0;
            }
            if (pending > 0) {
                return false;
            }
            if (lag >= 0) {
                return lag == 0;
            }
            return compareIds(lastDelivered, lastGenerated) >= 0;
        }
    }

    private final BusLayoutStore store;
    private final BusLayoutHolder holder;
    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final MessageBusProperties busProps;
    private final BusLayoutProperties props;
    private final String group;
    private final MeterRegistry meters;
    private final Duration runtimeMemberTtl;

    /**
     * 布局与「它的上一 epoch」封口时刻的不可变快照，两者总是一起发布：调用方不会看到新布局配旧的封口时刻。
     * sealedAt 只属于 {@code layout.prevEpoch()}；布局的 epoch 或 prevEpoch 一变，封口时刻随之清空，重新从 store 读。
     */
    private record Snapshot(BusLayout layout, Long sealedAt) {
    }

    /** 本进程最近的快照；布局只增不退（与持有者一致）。只在持有 snapshotLock 时替换。 */
    private volatile Snapshot snapshot = new Snapshot(null, null);
    private final Object snapshotLock = new Object();
    private final AtomicLong lateEntries = new AtomicLong();
    /** 旧流键 → 已计入迟到的最后一条 id，避免同一条每轮重复计数。 */
    private final Map<String, String> lateSeen = new ConcurrentHashMap<>();
    /** 流键 → 最近一次采集的积压（NaN = 未知）。 */
    private final Map<String, Double> lagValues = new ConcurrentHashMap<>();
    private final Map<String, Meter> lagGauges = new ConcurrentHashMap<>();
    /** 已删除的旧流键 → 补删截止时刻（本机毫秒）。 */
    private final Map<String, Long> recentlyDeleted = new ConcurrentHashMap<>();
    private final Map<String, Long> warnAt = new ConcurrentHashMap<>();
    private long nextLagAt;
    private ScheduledExecutorService timer;

    /** Spring 装配：运行时成员的存活时长取 {@code conduit.rules.runtime.member-ttl}（缺省 15 秒）。 */
    @Autowired
    public BusLayoutService(BusLayoutStore store, BusLayoutHolder holder, StringRedisTemplate redis, JdbcTemplate jdbc,
                            MessageBusProperties busProps, BusLayoutProperties props, PipelineProperties pipelineProps,
                            MeterRegistry meters,
                            @Value("${conduit.rules.runtime.member-ttl:15s}") Duration runtimeMemberTtl) {
        // 布局的 epoch 0 固定为缺省旧单流键；自定义 stream-key 时升级、封口与清理会指错流，启动即失败
        busProps.requireLegacyStreamKey();
        this.store = store;
        this.holder = holder;
        this.redis = redis;
        this.jdbc = jdbc;
        this.busProps = busProps;
        this.props = props;
        this.group = pipelineProps.group();
        this.meters = meters;
        this.runtimeMemberTtl = runtimeMemberTtl;
    }

    /** 当前布局；尚未读到（Redis 不可用或尚未初始化）时为空。 */
    public Optional<BusLayout> layout() {
        return Optional.ofNullable(snapshot.layout());
    }

    /** 布局是否已就绪：入库流水线在此之前不读取，避免用 MKSTREAM 建出旧单流、使全新安装被误判为升级。 */
    public boolean layoutReady() {
        return snapshot.layout() != null;
    }

    /** 布局与切换状态的快照。 */
    public LayoutState state() {
        Snapshot snap = snapshot;
        BusLayout l = snap.layout();
        Long sealed = l == null || l.prevEpoch() == null ? null : snap.sealedAt();
        Long deleteAfter = sealed == null ? null : sealed + busProps.prevRetention().toMillis();
        return new LayoutState(l, sealed, deleteAfter, lateEntries.get());
    }

    /**
     * 切换到新的流条数（只做 Redis 中的原子切换并更新本进程的持有者；前置检查由调用方负责）。
     *
     * @throws dev.conduit.common.bus.LayoutConflictException 切换进行中或不是当前 S 的 2 倍
     */
    public BusLayout switchTo(int newStreams) {
        BusLayout switched = store.switchTo(newStreams);
        publish(switched);
        log.info("Bus layout switch requested: epoch {} (S={}), previous epoch {} (S={})", switched.epoch(),
                switched.streams(), switched.prevEpoch(), switched.prevStreams());
        return switched;
    }

    /**
     * 指定 epoch 的流是否已封口（不会再有新条目）。早于上一 epoch 的一律视为已封口（切换早已完成）；
     * 当前及更新的 epoch 未封口；上一 epoch 先看同一快照里属于它的封口时刻，没有再查 store 中的封口记录。
     * 布局与封口时刻取自同一个快照，缓存的封口时刻只回答它所属的那个 epoch。
     */
    public boolean isSealed(long epoch) {
        Snapshot snap = snapshot;
        BusLayout l = snap.layout();
        if (l == null || epoch >= l.epoch()) {
            return false;
        }
        if (l.prevEpoch() == null || epoch < l.prevEpoch()) {
            return true;
        }
        if (epoch != l.prevEpoch()) {
            return false;
        }
        if (snap.sealedAt() != null) {
            return true;
        }
        return store.sealedAt(epoch).isPresent();
    }

    /** 入库还没读到的消息总数（各流最近一次采样之和，每 10 秒更新）；还没有采样时为 0。 */
    public double backlog() {
        return lagValues.values().stream().filter(v -> !v.isNaN()).mapToDouble(Double::doubleValue).sum();
    }

    /**
     * 记录旧 epoch 封口后的迟到条目：累加计数与 {@code conduit.rules.runtime.late_epoch{stream}}，WARN 每 10 分钟最多一条。
     *
     * @param streamKey 收到迟到条目的旧流
     * @param entries   条数（非正数忽略）
     */
    public void recordLateEpoch(String streamKey, long entries) {
        if (entries <= 0) {
            return;
        }
        lateEntries.addAndGet(entries);
        Counter.builder(LATE_EPOCH).description("Entries written to a bus stream after its epoch was sealed")
                .tag("stream", streamKey).register(meters).increment(entries);
        warnThrottled("late-epoch", "Sealed bus stream {} received {} late entries (ingested; skipped by rules runtime)",
                streamKey, entries);
    }

    /** 启动守护线程，首轮立即执行。幂等。阶段早于流水线（流水线在布局就绪前等待）、晚于其停止。 */
    @Override
    public synchronized void start() {
        if (timer != null && !timer.isShutdown()) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "bus-layout");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(this::tick, 0, props.interval().toMillis(), TimeUnit.MILLISECONDS);
        log.debug("Bus layout service started: interval={} sealGrace={} prevRetention={}", props.interval(),
                busProps.sealGrace(), busProps.prevRetention());
    }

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

    /** 先于流水线（默认阶段 {@code Integer.MAX_VALUE}）启动、后于它停止。 */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 10;
    }

    /** 定时线程入口：一轮布局检查，到期时再采集积压；任何异常都不能逃出，否则后续执行会被静默取消。 */
    private void tick() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            warnThrottled("round", "Bus layout round failed (will retry): {}", e.toString());
        } catch (Throwable t) {
            log.error("Bus layout round failed unexpectedly, will retry next run", t);
        }
        long now = System.currentTimeMillis();
        if (now >= nextLagAt) {
            nextLagAt = now + props.lagInterval().toMillis();
            try {
                collectLag();
            } catch (RuntimeException e) {
                log.debug("Pipeline lag collection failed: {}", e.toString());
            }
        }
    }

    /**
     * 执行一轮（见类注释的 1～5 步）。Redis / 数据库出错时抛出，由定时线程记 WARN、下一轮重试；
     * 初始化失败单独限频 WARN 并直接返回。测试直接调用。
     */
    synchronized void runOnce() {
        BusLayout l = loadOrInit();
        if (l == null) {
            return;
        }
        l = publish(l);
        if (l.prevEpoch() == null) {
            redeleteRecent();
            return;
        }
        long prev = l.prevEpoch();
        Long sealed = store.sealedAt(prev).orElse(null);
        if (sealed == null) {
            sealed = trySeal(l);
        }
        recordSeal(l, sealed);
        if (sealed != null) {
            if (prev >= 1) {
                detectLate(l);
            }
            tryCleanup(l, sealed);
        }
        redeleteRecent();
    }

    /** 读布局；没有时原子初始化。失败返回 null（限频 WARN）。 */
    private BusLayout loadOrInit() {
        try {
            Optional<BusLayout> existing = store.read();
            if (existing.isPresent()) {
                return existing.get();
            }
            boolean upgrading = store.exists(BusLayout.LEGACY_KEY) || !store.liveTransportMembers().isEmpty();
            BusLayout created = store.initIfAbsent(busProps.initialStreams(), upgrading);
            log.info("Bus layout initialized: epoch {} S={} prevEpoch={} (upgrading={})", created.epoch(),
                    created.streams(), created.prevEpoch(), upgrading);
            return created;
        } catch (RuntimeException e) {
            warnThrottled("init", "Failed to read or initialize bus layout (will retry): {}", e.toString());
            return null;
        }
    }

    /**
     * 交给持有者并原子替换快照；持有者忽略更旧的 epoch，快照同样不回退。同一次切换（epoch 与 prevEpoch 都不变）
     * 保留已知的封口时刻，否则清空（不会把旧 epoch 的封口当成新 prevEpoch 的）。返回实际生效的布局。
     */
    private BusLayout publish(BusLayout l) {
        holder.apply(l);
        BusLayout effective = holder.current().orElse(l);
        synchronized (snapshotLock) {
            Snapshot old = snapshot;
            Long keep = old.layout() != null && sameSwitch(old.layout(), effective) ? old.sealedAt() : null;
            snapshot = new Snapshot(effective, keep);
        }
        return effective;
    }

    /** 记录布局 l 的上一 epoch 的封口时刻；快照已换成别的切换（并发的 switchTo）时丢弃，不张冠李戴。 */
    private void recordSeal(BusLayout l, Long sealed) {
        synchronized (snapshotLock) {
            Snapshot cur = snapshot;
            if (cur.layout() != null && sameSwitch(cur.layout(), l)) {
                snapshot = new Snapshot(cur.layout(), sealed);
            }
        }
    }

    /** 两个布局属于同一次切换：epoch 与 prevEpoch 都相同。 */
    private static boolean sameSwitch(BusLayout a, BusLayout b) {
        return a.epoch() == b.epoch() && java.util.Objects.equals(a.prevEpoch(), b.prevEpoch());
    }

    /** 封口判据（Redis 时钟）：超过 grace，且存活 transport 全部已切换（没有存活实例也要等满 grace）。返回封口时刻或 null。 */
    private Long trySeal(BusLayout l) {
        long now = store.redisTimeMillis();
        if (now - l.switchedAt() <= busProps.sealGrace().toMillis()) {
            return null;
        }
        List<String> live = store.liveTransportMembers();
        Set<String> switched = store.switchedMembers(l.epoch());
        if (!switched.containsAll(live)) {
            if (log.isDebugEnabled()) {
                List<String> missing = new ArrayList<>(live);
                missing.removeAll(switched);
                log.debug("Bus epoch {} not sealed yet, transports not switched to epoch {}: {}", l.prevEpoch(),
                        l.epoch(), missing);
            }
            return null;
        }
        store.seal(l.prevEpoch());
        long at = store.sealedAt(l.prevEpoch()).orElse(now);
        log.info("Bus epoch {} sealed: {} live transport(s) switched to epoch {}", l.prevEpoch(), live.size(), l.epoch());
        return at;
    }

    /** 已交接的旧流在存档位置之后若仍有条目，按迟到写入计数（同一条只计一次）。 */
    private void detectLate(BusLayout l) {
        long prev = l.prevEpoch();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select stream_index, resume_id from rule_stream_checkpoint where epoch = ? and handed_over", prev);
        for (Map<String, Object> row : rows) {
            String key = BusLayout.key(prev, ((Number) row.get("stream_index")).intValue());
            String resume = String.valueOf(row.get("resume_id"));
            String seen = lateSeen.get(key);
            String from = seen != null && compareIds(seen, resume) > 0 ? seen : resume;
            List<?> reply = redis.execute(LATE_ENTRIES, List.of(key), from, String.valueOf(LATE_SCAN_LIMIT));
            long count = reply == null || reply.isEmpty() ? 0 : ((Number) reply.get(0)).longValue();
            if (count > 0) {
                lateSeen.put(key, String.valueOf(reply.get(1)));
                recordLateEpoch(key, count);
            }
        }
    }

    /**
     * 删除旧流：超过保留期（Redis 时钟）、全部已确认、需要时已交接。先清 prevEpoch 并让本进程的持有者不再读旧流，
     * 再删流——读取用 MKSTREAM 建组，先删流会被并发的读取重新建出来；其他实例在下一轮刷新前仍可能重建空流，由补删处理。
     */
    private void tryCleanup(BusLayout l, long sealed) {
        long now = store.redisTimeMillis();
        if (now - sealed <= busProps.prevRetention().toMillis()) {
            return;
        }
        List<String> prevKeys = l.prevKeys();
        List<String> notDrained = new ArrayList<>();
        for (String key : prevKeys) {
            GroupInfo info = groupInfo(key);
            if (!info.drained()) {
                notDrained.add(key + "(pending=" + info.pending() + ", lag=" + info.lag() + ")");
            }
        }
        if (!notDrained.isEmpty()) {
            warnThrottled("cleanup", "Retention of bus epoch {} elapsed but streams still have unacknowledged entries, keeping them: {}",
                    l.prevEpoch(), notDrained);
            return;
        }
        if (l.prevEpoch() >= 1 && runtimeMembersAlive() && !allHandedOver(l)) {
            log.debug("Bus epoch {} not deleted yet: rules runtime has not handed over all streams", l.prevEpoch());
            return;
        }
        store.clearPrev(l.prevEpoch());
        store.read().ifPresent(this::publish);
        redis.delete(prevKeys);
        long deadline = System.currentTimeMillis() + REDELETE_WINDOW_MILLIS;
        for (String key : prevKeys) {
            recentlyDeleted.put(key, deadline);
            lateSeen.remove(key);
            removeLagGauge(key);
        }
        log.info("Deleted bus epoch {} streams ({} stream(s)) after retention", l.prevEpoch(), prevKeys.size());
    }

    /** 补删最近删除、又被过期布局的读取重建出来的空旧流；截止时刻过后不再关注。 */
    private void redeleteRecent() {
        long now = System.currentTimeMillis();
        recentlyDeleted.entrySet().removeIf(e -> now > e.getValue());
        for (String key : recentlyDeleted.keySet()) {
            Long deleted = redis.execute(DELETE_IF_EMPTY, List.of(key));
            if (deleted != null && deleted > 0) {
                log.debug("Removed recreated empty bus stream {}", key);
            }
        }
    }

    /** 是否有存活的规则运行时成员（心跳在 member-ttl 之内，数据库时钟）。 */
    private boolean runtimeMembersAlive() {
        Boolean alive = jdbc.queryForObject(
                "select exists(select 1 from rule_runtime_member where heartbeat_at > now() - (? * interval '1 millisecond'))",
                Boolean.class, runtimeMemberTtl.toMillis());
        return Boolean.TRUE.equals(alive);
    }

    /** 旧 epoch 的每条流都已交接给新 epoch。 */
    private boolean allHandedOver(BusLayout l) {
        Integer handedOver = jdbc.queryForObject(
                "select count(*) from rule_stream_checkpoint where epoch = ? and handed_over", Integer.class,
                l.prevEpoch());
        return handedOver != null && handedOver >= l.prevStreams();
    }

    /**
     * 采集入库积压仪表：对当前与上一 epoch 的每条流读一次消费组的 lag（未知为 NaN），不再可读的流移除仪表。测试直接调用。
     */
    void collectLag() {
        BusLayout l = snapshot.layout();
        if (l == null) {
            return;
        }
        Set<String> keys = new HashSet<>(l.currentKeys());
        keys.addAll(l.prevKeys());
        for (String key : keys) {
            GroupInfo info = groupInfo(key);
            lagValues.put(key, info.groupFound() && info.lag() >= 0 ? (double) info.lag() : Double.NaN);
            lagGauges.computeIfAbsent(key, k -> Gauge.builder(PIPELINE_LAG, lagValues, m -> m.getOrDefault(k, Double.NaN))
                    .description("Entries in the bus stream not yet delivered to the ingest consumer group")
                    .tag("stream", k)
                    .register(meters));
        }
        for (String key : List.copyOf(lagGauges.keySet())) {
            if (!keys.contains(key)) {
                removeLagGauge(key);
            }
        }
    }

    private void removeLagGauge(String key) {
        Meter gauge = lagGauges.remove(key);
        if (gauge != null) {
            meters.remove(gauge);
        }
        lagValues.remove(key);
    }

    private GroupInfo groupInfo(String key) {
        List<?> r = redis.execute(GROUP_INFO, List.of(key), group);
        if (r == null || r.size() < 6) {
            throw new IllegalStateException("bus-stream-group-info.lua returned " + r + " for " + key);
        }
        return new GroupInfo(num(r.get(0)) == 1, num(r.get(1)) == 1, num(r.get(2)), num(r.get(3)),
                String.valueOf(r.get(4)), String.valueOf(r.get(5)));
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }

    /**
     * 比较两个流条目 id（{@code 毫秒-序号}，序号缺省为 0）；空串视为最小。
     *
     * @return 负数 / 0 / 正数 分别表示 a 小于 / 等于 / 大于 b
     */
    static int compareIds(String a, String b) {
        long[] x = parseId(a);
        long[] y = parseId(b);
        int c = Long.compareUnsigned(x[0], y[0]);
        return c != 0 ? c : Long.compareUnsigned(x[1], y[1]);
    }

    private static long[] parseId(String id) {
        if (id == null || id.isEmpty()) {
            return new long[]{0, 0};
        }
        int dash = id.indexOf('-');
        if (dash < 0) {
            return new long[]{Long.parseUnsignedLong(id), 0};
        }
        return new long[]{Long.parseUnsignedLong(id.substring(0, dash)), Long.parseUnsignedLong(id.substring(dash + 1))};
    }

    /** 按类别限频的 WARN：同一类别 10 分钟最多一条，其余降为 DEBUG。 */
    private void warnThrottled(String kind, String message, Object... args) {
        long now = System.currentTimeMillis();
        Long last = warnAt.get(kind);
        if (last == null || now - last >= WARN_INTERVAL_MILLIS) {
            warnAt.put(kind, now);
            log.warn(message, args);
        } else {
            log.debug(message, args);
        }
    }
}
