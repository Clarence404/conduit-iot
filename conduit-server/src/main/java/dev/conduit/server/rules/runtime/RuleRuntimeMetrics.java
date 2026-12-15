package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * 规则运行时的指标（spec 第 8 节，前缀 {@code conduit.rules.runtime.}）与本实例持有流的状态快照。
 *
 * <ul>
 *   <li>{@code streams.held}：本实例正在处理的流数；{@code handoff.waiting}：等待交接的流数；</li>
 *   <li>{@code lag{stream}}（毫秒）、{@code lag.ratio{stream}}、{@code checkpoint.age{stream}}（毫秒）：每条持有的流一组，
 *       不再持有即移除。积压按时间度量：流尾条目 id 的毫秒 − 已处理位置的毫秒；比例 = 积压 ÷ 保留窗口（当前时间 − 流首条目的毫秒）；</li>
 *   <li>{@code checkpoint.duration}（计时器）、{@code state.bytes}（本实例全部持有流的状态字节合计）；</li>
 *   <li>{@code gap{stream}}：存档位置早于流首（被 MAXLEN 裁剪）的次数；{@code skipped{reason}}：跳过的条数
 *       （解码跳过、处理器缺陷 {@code PROCESSOR_ERROR}，以及按日累计的晚到数据 {@code LATE_FOR_DAY}）；{@code effects{result}}：副作用 applied / duplicate；
 *       {@code timers.orphaned}：到期时状态已不存在而被丢弃的定时器数。</li>
 * </ul>
 * {@code late_epoch} 由 {@link dev.conduit.server.bus.BusLayoutService} 统一计数（已交接旧流在存档位置之后的条目），
 * 运行时不再重复计数。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RuleRuntimeMetrics {

    static final String PREFIX = "conduit.rules.runtime.";

    /**
     * 一条持有的流的状态（平台页与告警使用）。
     *
     * @param lagMs           积压（毫秒），尚未测量为 0
     * @param windowMs        保留窗口（毫秒），流为空为 0
     * @param checkpointAgeMs 距上次成功存档（尚未存档时距开始处理）的毫秒数
     * @param slots           本流中有状态的槽数
     * @param stateBytes      本流状态的压缩字节数（按最近一次编码）
     */
    public record StreamStatus(long epoch, int index, String owner, long lagMs, long windowMs, long checkpointAgeMs,
                               int slots, long stateBytes) {
    }

    /** 一条持有流的可变计量，由该流的处理线程更新、其他线程读取。 */
    public static final class StreamGauges {
        private final StreamRef ref;
        private final String owner;
        private final String streamKey;
        private final List<Meter> meters = new ArrayList<>();
        private volatile long lagMs;
        private volatile long windowMs;
        private volatile long lastCheckpointAt;
        private volatile int slots;
        private volatile long stateBytes;

        StreamGauges(StreamRef ref, String owner, long now) {
            this.ref = ref;
            this.owner = owner;
            this.streamKey = BusLayout.key(ref.epoch(), ref.index());
            this.lastCheckpointAt = now;
        }

        /** 流键（指标标签）。 */
        public String streamKey() {
            return streamKey;
        }

        /** 记录一次积压测量。 */
        void lag(long lagMs, long windowMs) {
            this.lagMs = lagMs;
            this.windowMs = windowMs;
        }

        /** 记录一次成功存档的时刻与状态规模。 */
        void checkpointed(long at, int slots, long stateBytes) {
            this.lastCheckpointAt = at;
            this.slots = slots;
            this.stateBytes = stateBytes;
        }

        /** 只更新状态规模（加载存档后）。 */
        void state(int slots, long stateBytes) {
            this.slots = slots;
            this.stateBytes = stateBytes;
        }

        double ratio() {
            return windowMs <= 0 ? 0.0 : (double) lagMs / windowMs;
        }
    }

    private final MeterRegistry meters;
    private final LongSupplier clock;
    private final Set<StreamGauges> active = ConcurrentHashMap.newKeySet();
    private final AtomicInteger waiting = new AtomicInteger();
    private final Timer checkpointDuration;

    /** Spring 装配：时钟为系统毫秒。 */
    @Autowired
    public RuleRuntimeMetrics(MeterRegistry meters) {
        this(meters, System::currentTimeMillis);
    }

    /** 测试装配：时钟可注入。 */
    RuleRuntimeMetrics(MeterRegistry meters, LongSupplier clock) {
        this.meters = meters;
        this.clock = clock;
        Gauge.builder(PREFIX + "streams.held", active, Set::size)
                .description("Bus streams currently processed by this rules runtime instance").register(meters);
        Gauge.builder(PREFIX + "handoff.waiting", waiting, AtomicInteger::get)
                .description("New-epoch streams waiting for their slots to be handed over").register(meters);
        Gauge.builder(PREFIX + "state.bytes", active,
                        s -> s.stream().mapToLong(g -> g.stateBytes).sum())
                .description("Compressed rule state bytes of the streams held by this instance").register(meters);
        checkpointDuration = Timer.builder(PREFIX + "checkpoint.duration")
                .description("Duration of a fenced checkpoint transaction").register(meters);
    }

    /** 开始处理一条流：登记该流的仪表并返回其计量句柄。 */
    StreamGauges register(StreamRef ref, String owner) {
        StreamGauges g = new StreamGauges(ref, owner, clock.getAsLong());
        g.meters.add(Gauge.builder(PREFIX + "lag", g, x -> x.lagMs).tag("stream", g.streamKey)
                .description("Rules runtime backlog in milliseconds of stream time").register(meters));
        g.meters.add(Gauge.builder(PREFIX + "lag.ratio", g, StreamGauges::ratio).tag("stream", g.streamKey)
                .description("Rules runtime backlog as a fraction of the stream retention window").register(meters));
        g.meters.add(Gauge.builder(PREFIX + "checkpoint.age", g, x -> clock.getAsLong() - x.lastCheckpointAt)
                .tag("stream", g.streamKey).description("Milliseconds since the last successful checkpoint")
                .register(meters));
        active.add(g);
        return g;
    }

    /** 停止处理一条流：移除该流的仪表。重复调用无害。 */
    void unregister(StreamGauges g) {
        if (g == null || !active.remove(g)) {
            return;
        }
        g.meters.forEach(meters::remove);
    }

    /**
     * 跳过一条消息：运行时的解码跳过与 {@code PROCESSOR_ERROR}，以及处理器自己判定的跳过
     * （如按日累计的 {@code LATE_FOR_DAY}：所属日已判定后才到的数据）。
     */
    public void skipped(String reason) {
        Counter.builder(PREFIX + "skipped").tag("reason", reason)
                .description("Bus entries skipped by the rules runtime (already dead-lettered by ingest)")
                .register(meters).increment();
    }

    /** 孤儿定时器（状态已不存在、到期时被丢弃）累计 n 个：{@code timers.orphaned}。 */
    void timersOrphaned(long n) {
        if (n > 0) {
            Counter.builder(PREFIX + "timers.orphaned")
                    .description("Timers dropped because their processor state no longer existed")
                    .register(meters).increment(n);
        }
    }

    /** 副作用的结果：applied（已执行）或 duplicate（键已存在，视为已做过）。 */
    void effect(String result) {
        Counter.builder(PREFIX + "effects").tag("result", result)
                .description("Rule side effects by result").register(meters).increment();
    }

    /** 记录一次截断：存档位置之后的条目已被裁剪，对规则不可见。 */
    void gap(String streamKey) {
        Counter.builder(PREFIX + "gap").tag("stream", streamKey)
                .description("Times a stream was trimmed past the rules runtime checkpoint").register(meters).increment();
    }

    /** 等待交接的流数增减。 */
    void waiting(int delta) {
        waiting.addAndGet(delta);
    }

    /** 存档耗时计时器。 */
    Timer checkpointDuration() {
        return checkpointDuration;
    }

    /** 本实例持有流的状态快照，按 epoch、流号排序。 */
    public List<StreamStatus> snapshot() {
        long now = clock.getAsLong();
        return active.stream()
                .sorted(Comparator.comparingLong((StreamGauges g) -> g.ref.epoch()).thenComparingInt(g -> g.ref.index()))
                .map(g -> new StreamStatus(g.ref.epoch(), g.ref.index(), g.owner, g.lagMs, g.windowMs,
                        now - g.lastCheckpointAt, g.slots, g.stateBytes))
                .toList();
    }
}
