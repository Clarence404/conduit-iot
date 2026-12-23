package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.BusLayoutStore;
import dev.conduit.common.bus.BusSlots;
import dev.conduit.common.bus.LayoutConflictException;
import dev.conduit.common.bus.MessageBusProperties;
import dev.conduit.server.bus.BusLayoutService;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.InstanceView;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.LayoutView;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.StatusView;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.StreamView;
import dev.conduit.server.web.ApiException;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 规则运行时的平台接口逻辑与告警（V0.5-A spec 3.4、8）。
 *
 * <p><b>状态</b>只读数据库（成员、租约、存档、槽状态）与 Redis（布局），不用本实例的内存指标，因此任一 server 实例
 * （包括本实例没有启用运行时的）都能回答；积压值是持有者最近一次存档时的测量，最多落后一个存档间隔。
 * 本类不依赖只在运行时启用时才存在的 bean（分配器、指标等用 {@link ObjectProvider} 可选取得）。
 *
 * <p><b>扩容</b>只接受当前 S 的 2 倍（且 ≤ 1024）、没有进行中的切换；有存活的运行时成员时，任一当前流无持有者、
 * 积压比例超过 10 %、或存档缺失 / 超过 60 秒未更新（按数据库时间）都拒绝（切换后新流要在保留窗口内被接上；
 * 积压值来自最近一次存档，持有者卡住时旧存档的积压不可信）；没有存活成员则不检查。
 *
 * <p><b>告警</b>每 10 秒检查一次（本实例启用运行时时），只看本实例持有的流：积压比例 ≥ 50 %、存档超过 60 秒未成功、
 * gap / late_epoch 计数增加；同一类 WARN 每 10 分钟最多一条，不记 payload。
 */
@Service
public class RulesRuntimeService implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RulesRuntimeService.class);

    /** 扩容允许的最大积压比例（超过则拒绝）。 */
    static final double SCALE_MAX_LAG_RATIO = 0.10;
    /** 扩容要求每条当前流的存档在这个时长内更新过（数据库时间）。 */
    static final long SCALE_MAX_CHECKPOINT_AGE_MS = 60_000L;
    /** 告警的积压比例阈值。 */
    static final double ALARM_LAG_RATIO = 0.50;
    /** 存档超过该时长未成功即告警。 */
    static final long ALARM_CHECKPOINT_AGE_MS = 60_000L;
    /** 同一类 WARN 的最小间隔。 */
    static final long WARN_INTERVAL_MS = 600_000L;
    private static final long ALARM_PERIOD_SECONDS = 10;

    private final BusLayoutStore store;
    private final JdbcTemplate jdbc;
    private final MessageBusProperties busProps;
    private final RuleRuntimeProperties props;
    private final MeterRegistry meters;
    private final ObjectProvider<BusLayoutService> layoutService;
    private final ObjectProvider<StreamAllocator> allocator;
    private final long memberTtlMs;
    private final LongSupplier clock;

    private final Map<String, Long> warnAt = new ConcurrentHashMap<>();
    private double lastGap = -1;
    private double lastLate = -1;
    private ScheduledExecutorService timer;

    @Autowired
    public RulesRuntimeService(BusLayoutStore store, JdbcTemplate jdbc, MessageBusProperties busProps,
                               RuleRuntimeProperties props, MeterRegistry meters,
                               ObjectProvider<BusLayoutService> layoutService,
                               ObjectProvider<StreamAllocator> allocator,
                               @Value("${conduit.rules.runtime.member-ttl:15s}") Duration memberTtl) {
        this(store, jdbc, busProps, props, meters, layoutService, allocator, memberTtl, System::currentTimeMillis);
    }

    RulesRuntimeService(BusLayoutStore store, JdbcTemplate jdbc, MessageBusProperties busProps,
                        RuleRuntimeProperties props, MeterRegistry meters, ObjectProvider<BusLayoutService> layoutService,
                        ObjectProvider<StreamAllocator> allocator, Duration memberTtl, LongSupplier clock) {
        this.store = store;
        this.jdbc = jdbc;
        this.busProps = busProps;
        this.props = props;
        this.meters = meters;
        this.layoutService = layoutService;
        this.allocator = allocator;
        this.memberTtlMs = memberTtl.toMillis();
        this.clock = clock;
    }

    // ------------------------------------------------------------------ 状态

    /** 状态总览：布局、各流（当前 epoch 与未交接完的上一 epoch ≥ 1）、存活实例。布局未初始化时返回空流与空实例之外的部分为空。 */
    public StatusView status() {
        BusLayout l = store.read().orElse(null);
        if (l == null) {
            return new StatusView(null, List.of(), instances(Map.of()));
        }
        List<StreamView> streams = new ArrayList<>();
        Map<String, Integer> held = new HashMap<>();
        if (l.prevEpoch() != null && l.prevEpoch() >= 1) {
            streams.addAll(streamsOf(l.prevEpoch(), l.prevStreams(), held));
        }
        streams.addAll(streamsOf(l.epoch(), l.streams(), held));
        return new StatusView(layoutView(l), streams, instances(held));
    }

    /** 某 epoch 的全部流（0..streams-1）：租约持有者（仅有效租约）、存档测量、负责的槽数。held 累加每个持有者的流数。 */
    private List<StreamView> streamsOf(long epoch, int streams, Map<String, Integer> held) {
        Map<Integer, String> owners = new HashMap<>();
        jdbc.query("select stream_index, owner from rule_stream_lease "
                + "where epoch = ? and owner is not null and lease_until > now()", rs -> {
            owners.put(rs.getInt("stream_index"), rs.getString("owner"));
            held.merge(rs.getString("owner"), 1, Integer::sum);
        }, epoch);
        record Cp(Long lag, Long window, Long bytes, long at) {
        }
        Map<Integer, Cp> checkpoints = new HashMap<>();
        jdbc.query("select stream_index, lag_ms, window_ms, state_bytes, "
                + "(extract(epoch from updated_at) * 1000)::bigint as at from rule_stream_checkpoint where epoch = ?",
                rs -> {
                    checkpoints.put(rs.getInt("stream_index"), new Cp(boxed(rs.getObject("lag_ms")),
                            boxed(rs.getObject("window_ms")), boxed(rs.getObject("state_bytes")), rs.getLong("at")));
                }, epoch);
        int[] slotsPerStream = new int[streams];
        jdbc.query("select slot from rule_slot_state", rs -> {
            slotsPerStream[BusSlots.streamOf(rs.getInt("slot"), streams)]++;
        });
        List<StreamView> out = new ArrayList<>(streams);
        for (int i = 0; i < streams; i++) {
            Cp cp = checkpoints.get(i);
            Double ratio = cp == null || cp.lag() == null ? null : ratio(cp.lag(), cp.window());
            out.add(new StreamView(epoch, i, owners.get(i), cp == null ? null : cp.lag(), cp == null ? null : cp.window(),
                    ratio, cp == null ? null : cp.at(), slotsPerStream[i], cp == null ? null : cp.bytes()));
        }
        return out;
    }

    private static Long boxed(Object o) {
        return o == null ? null : ((Number) o).longValue();
    }

    /** 积压比例：窗口缺失或为 0 视为 0。 */
    static double ratio(long lagMs, Long windowMs) {
        return windowMs == null || windowMs <= 0 ? 0.0 : (double) lagMs / windowMs;
    }

    private List<InstanceView> instances(Map<String, Integer> held) {
        Map<String, Integer> counts = new HashMap<>(held);
        List<InstanceView> out = new ArrayList<>();
        jdbc.query("select instance_id, (extract(epoch from heartbeat_at) * 1000)::bigint as at from rule_runtime_member "
                + "where heartbeat_at > now() - (? * interval '1 millisecond') order by instance_id", rs -> {
            out.add(new InstanceView(rs.getString("instance_id"), rs.getLong("at"),
                    counts.getOrDefault(rs.getString("instance_id"), 0)));
        }, memberTtlMs);
        return out;
    }

    private LayoutView layoutView(BusLayout l) {
        Long sealed = null;
        Long deleteAfter = null;
        if (l.prevEpoch() != null) {
            sealed = store.sealedAt(l.prevEpoch()).orElse(null);
            deleteAfter = sealed == null ? null : sealed + busProps.prevRetention().toMillis();
        }
        BusLayoutService svc = layoutService.getIfAvailable();
        return new LayoutView(l.epoch(), l.streams(), l.prevEpoch(), l.prevStreams(), l.switchedAt(), sealed,
                deleteAfter, svc == null ? 0 : svc.state().lateEpochEntries());
    }

    // ------------------------------------------------------------------ 扩容

    /**
     * 把流条数翻倍。检查顺序：目标合法（400）→ 没有进行中的切换（409）→ 运行时就绪（409）→ 原子切换。
     *
     * @param newStreams 目标 S（须为当前 S 的 2 倍且不超过 1024）
     * @param operator   操作人（记入 INFO 日志）
     * @throws ApiException 400 {@code INVALID_STREAM_COUNT}；409 {@code LAYOUT_SWITCH_IN_PROGRESS} / {@code RUNTIME_NOT_READY} / {@code LAYOUT_NOT_READY}
     */
    public LayoutView scale(Integer newStreams, String operator) {
        BusLayout l = store.read().orElseThrow(() -> ApiException.legacy(HttpStatus.CONFLICT,
                "总线布局尚未初始化", "LAYOUT_NOT_READY"));
        if (newStreams == null || newStreams > BusSlots.SLOTS || newStreams != l.streams() * 2L) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST,
                    "流条数只能是当前 " + l.streams() + " 的 2 倍，且不超过 " + BusSlots.SLOTS, "INVALID_STREAM_COUNT");
        }
        if (l.prevEpoch() != null) {
            throw ApiException.legacy(HttpStatus.CONFLICT, "上一次布局切换尚未完成", "LAYOUT_SWITCH_IN_PROGRESS");
        }
        checkRuntimeReady(l);
        BusLayout switched;
        try {
            BusLayoutService svc = layoutService.getIfAvailable();
            switched = svc != null ? svc.switchTo(newStreams) : store.switchTo(newStreams);
        } catch (LayoutConflictException e) {
            throw conflict(e);
        }
        log.info("Bus layout scaled by {}: S {} -> {}, epoch {} -> {}", operator, l.streams(), switched.streams(),
                l.epoch(), switched.epoch());
        return layoutView(switched);
    }

    /** 把布局冲突异常映射为 REST 异常：流条数不合法 400，其余 409。 */
    public static ApiException conflict(LayoutConflictException e) {
        if ("INVALID_STREAM_COUNT".equals(e.code())) {
            return ApiException.legacy(HttpStatus.BAD_REQUEST, "流条数不合法", e.code());
        }
        return ApiException.legacy(HttpStatus.CONFLICT, "布局切换被拒绝：" + e.code(), e.code());
    }

    /**
     * 有存活成员时：每条当前流都有持有者、存档在 60 秒内更新过（存档时刻与「现在」都取数据库时间，不受应用时钟偏差影响），
     * 且积压比例不超过 10 %；没有存活成员则不检查。处理线程空闲时也按存档间隔（缺省 5 秒）存档，正常持有的流不会超时。
     */
    private void checkRuntimeReady(BusLayout l) {
        Boolean alive = jdbc.queryForObject("select exists(select 1 from rule_runtime_member "
                + "where heartbeat_at > now() - (? * interval '1 millisecond'))", Boolean.class, memberTtlMs);
        if (!Boolean.TRUE.equals(alive)) {
            return;
        }
        Set<Integer> fresh = new HashSet<>(jdbc.queryForList("select stream_index from rule_stream_checkpoint "
                + "where epoch = ? and updated_at > now() - (? * interval '1 millisecond')", Integer.class,
                l.epoch(), SCALE_MAX_CHECKPOINT_AGE_MS));
        for (StreamView s : streamsOf(l.epoch(), l.streams(), new HashMap<>())) {
            if (s.owner() == null) {
                throw ApiException.legacy(HttpStatus.CONFLICT, "流 " + s.index() + " 暂无持有者，请稍后再试", "RUNTIME_NOT_READY");
            }
            if (!fresh.contains(s.index())) {
                throw ApiException.legacy(HttpStatus.CONFLICT, "流 " + s.index() + " 的规则处理超过 60 秒没有存档，请待其恢复后再试",
                        "RUNTIME_NOT_READY");
            }
            if (s.lagRatio() != null && s.lagRatio() > SCALE_MAX_LAG_RATIO) {
                throw ApiException.legacy(HttpStatus.CONFLICT, "流 " + s.index() + " 的规则处理积压超过保留窗口的 10 %，请待其追平后再试",
                        "RUNTIME_NOT_READY");
            }
        }
    }

    // ------------------------------------------------------------------ 告警

    @Override
    public synchronized void start() {
        if (timer != null || !props.enabled()) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rules-runtime-alarm");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                checkAlarms();
            } catch (Throwable e) {
                warnThrottled("alarm-error", "Rules runtime alarm check failed: {}", e.toString());
            }
        }, ALARM_PERIOD_SECONDS, ALARM_PERIOD_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null;
    }

    /**
     * 一轮告警检查（测试直接调用）：本实例持有的流积压比例 ≥ 50 %、存档超过 60 秒未成功，以及 gap / late_epoch
     * 计数较上一轮增加；每类 WARN 每 10 分钟最多一条。本实例没有分配器（运行时未启用）时只检查计数。
     */
    void checkAlarms() {
        StreamAllocator a = allocator.getIfAvailable();
        BusLayout l = a == null ? null : store.read().orElse(null);
        if (a != null && l != null) {
            Map<String, Long> ages = checkpointAgesMs();
            Set<String> mine = new HashSet<>();
            for (StreamView s : status().streams()) {
                if (!a.instanceId().equals(s.owner())) {
                    continue;
                }
                mine.add(s.epoch() + ":" + s.index());
                if (s.lagRatio() != null && s.lagRatio() >= ALARM_LAG_RATIO) {
                    warnThrottled("lag", "Rules runtime stream e{}:{} lag ratio {} (lag {} ms of window {} ms)",
                            s.epoch(), s.index(), String.format("%.2f", s.lagRatio()), s.lagMs(), s.windowMs());
                }
                Long age = ages.get(s.epoch() + ":" + s.index());
                if (age != null && age > ALARM_CHECKPOINT_AGE_MS) {
                    warnThrottled("checkpoint", "Rules runtime stream e{}:{} has no successful checkpoint for {} s",
                            s.epoch(), s.index(), age / 1000);
                }
            }
        }
        double gap = total(RuleRuntimeMetrics.PREFIX + "gap");
        double late = total("conduit.rules.runtime.late_epoch");
        if (lastGap >= 0 && gap > lastGap) {
            warnThrottled("gap", "Rules runtime stream trimmed past its checkpoint: {} new gap(s)", (long) (gap - lastGap));
        }
        if (lastLate >= 0 && late > lastLate) {
            warnThrottled("late", "Sealed bus stream received late entries: {} new", (long) (late - lastLate));
        }
        lastGap = gap;
        lastLate = late;
    }

    /**
     * 各流存档的年龄（毫秒），键为 {@code epoch:index}。年龄在 PostgreSQL 中以 {@code now() - updated_at} 计算：
     * 存档时刻与「现在」同取数据库时间，不受应用主机时钟偏差影响。
     */
    private Map<String, Long> checkpointAgesMs() {
        Map<String, Long> ages = new HashMap<>();
        jdbc.query("select epoch, stream_index, (extract(epoch from now() - updated_at) * 1000)::bigint as age_ms "
                + "from rule_stream_checkpoint", rs -> {
            ages.put(rs.getLong("epoch") + ":" + rs.getInt("stream_index"), rs.getLong("age_ms"));
        });
        return ages;
    }

    /** 某名称计数器的全部序列之和。 */
    private double total(String name) {
        double sum = 0;
        for (Meter m : meters.find(name).meters()) {
            if (m instanceof io.micrometer.core.instrument.Counter c) {
                sum += c.count();
            }
        }
        return sum;
    }

    /** WARN 按类别节流：每类至多每 10 分钟一条。 */
    private void warnThrottled(String kind, String message, Object... args) {
        long now = clock.getAsLong();
        Long last = warnAt.get(kind);
        if (last != null && now - last < WARN_INTERVAL_MS) {
            return;
        }
        warnAt.put(kind, now);
        log.warn(message, args);
    }
}
