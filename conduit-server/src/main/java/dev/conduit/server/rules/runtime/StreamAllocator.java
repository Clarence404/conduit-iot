package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.lease.Shares;
import dev.conduit.server.bus.BusLayoutService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 规则运行时的成员心跳与流租约分配（spec 第 5 节）。每个 server 实例一个，自带单线程守护执行器。
 *
 * <p>每 {@code heartbeat} 写成员心跳；每 {@code poll} 一轮：先续期全部持有的租约（失败立即通知 {@link Listener#lost}，
 * 并且本轮内先于对该流的任何其他操作），再按配额抢占或让出。可分配的流 = 当前 epoch 的全部流，加上
 * {@code prevEpoch ≥ 1} 时尚未完成交接（{@code handed_over} 为假或无存档行）的旧 epoch 流；epoch 0（升级前的旧单流）从不分配。
 * 配额取 {@link Shares#quota}（成员按 instance id 字典序），抢占顺序取 {@link Shares#preference}（rendezvous，减少成员变化时的移动）；
 * 超出配额且成员列表连续 {@code rebalance-stable}（10 秒）不变时，每轮让出一个（先 {@code lost} 再释放租约）。
 * 与 transport 的 IdentityAllocator 同一模式，区别是成员与租约在 PostgreSQL、时间取数据库 {@code now()}。
 *
 * <p>线程：心跳与分配都在本类的单个守护线程上执行，监听器回调也在该线程；监听器不得长时间阻塞
 * （阻塞会延误续期，导致租约过期被他人接手）。分配线程对每一轮捕获 {@link Throwable}，一轮出错不终止循环。
 * 续期时数据库出错一律当作丢失全部租约（宁可短暂没人处理，也不让两个实例同时处理一条流）。
 *
 * <p>{@code enabled=false} 时不注册成员、不认领。停止时通知并释放全部租约、删除成员行。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StreamAllocator implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(StreamAllocator.class);

    /** 成员列表连续不变多久才允许让出多余的流（与 transport 的 rebalance-stable 一致）。 */
    static final Duration DEFAULT_REBALANCE_STABLE = Duration.ofSeconds(10);

    /** instance_id 的最大长度（列为 varchar(64)）。 */
    private static final int MAX_ID_LENGTH = 64;

    /** 一条上行流：epoch 与流序号。 */
    public record StreamRef(long epoch, int index) {
    }

    /** 流归属变化的回调，在分配线程上同步执行，不得长时间阻塞。 */
    public interface Listener {
        /** 抢到一条流；token 是本次认领的租约号（存档写入的栅栏号）。 */
        void acquired(StreamRef ref, long token);

        /** 不再持有一条流（续期失败、被让出、停止）：必须立即停止处理、丢弃该流的内存状态，不得再写存档。 */
        void lost(StreamRef ref);
    }

    private final RuleRuntimeProperties props;
    private final RuntimeMemberMapper members;
    private final StreamLeaseMapper leases;
    private final StreamCheckpointMapper checkpoints;
    private final Supplier<Optional<BusLayout>> layout;
    private final String instanceId;
    private final Duration rebalanceStable;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    /** 一条持有的流：租约号与本地「最近一次认领 / 续期开始」的时刻（nanoTime，取调用数据库之前）。 */
    private record Held(long token, long startNanos) {
    }

    /**
     * 持有的流。写入只在分配线程（this 锁内）；{@link #held()} / {@link #heldTokens()} 不加锁直接读，
     * 因此分配线程卡在数据库调用时，调用方仍能立刻读到并发现本地已过期。
     */
    private final Map<StreamRef, Held> held = new ConcurrentHashMap<>();
    /** 处理线程已自行退出、待下一轮放弃的流及其租约号，见 {@link #abandon}。 */
    private final Map<StreamRef, Long> abandoned = new ConcurrentHashMap<>();
    private final LongSupplier nanoClock;
    /** 上一轮读到的成员列表及其开始稳定的时刻（nanoTime）。仅在 this 锁内读写。 */
    private List<String> lastMembers = List.of();
    private long membersSinceNanos;

    private ScheduledExecutorService executor;
    private boolean running;

    /** 生产装配：布局取自 {@link BusLayoutService}。 */
    @Autowired
    public StreamAllocator(RuleRuntimeProperties props, RuntimeMemberMapper members, StreamLeaseMapper leases,
                           StreamCheckpointMapper checkpoints, BusLayoutService layoutService) {
        this(props, members, leases, checkpoints, layoutService::layout, ProcessId.get(), DEFAULT_REBALANCE_STABLE);
    }

    /** 测试与内部装配：布局与实例 id、让出稳定时长可注入。 */
    StreamAllocator(RuleRuntimeProperties props, RuntimeMemberMapper members, StreamLeaseMapper leases,
                    StreamCheckpointMapper checkpoints, Supplier<Optional<BusLayout>> layout, String instanceId,
                    Duration rebalanceStable) {
        this(props, members, leases, checkpoints, layout, instanceId, rebalanceStable, System::nanoTime);
    }

    /** 同上，另可注入单调时钟（测试用）。 */
    StreamAllocator(RuleRuntimeProperties props, RuntimeMemberMapper members, StreamLeaseMapper leases,
                    StreamCheckpointMapper checkpoints, Supplier<Optional<BusLayout>> layout, String instanceId,
                    Duration rebalanceStable, LongSupplier nanoClock) {
        this.nanoClock = nanoClock;
        this.props = props;
        this.members = members;
        this.leases = leases;
        this.checkpoints = checkpoints;
        this.layout = layout;
        this.instanceId = instanceId;
        this.rebalanceStable = rebalanceStable;
    }

    /** 注册监听器（后续的流处理组件在装配时调用）。 */
    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    /** 本实例 id（成员表与租约 owner 使用）。 */
    public String instanceId() {
        return instanceId;
    }

    /**
     * 本地有效期的余量：{@code max(heartbeat, lease/5)}。本地时钟只能保守判断，
     * 在租约真正到期之前留出这段余量就把流视为已失去，避免与接手者重叠处理。
     */
    Duration localMargin() {
        Duration fifth = props.lease().dividedBy(5);
        return props.heartbeat().compareTo(fifth) > 0 ? props.heartbeat() : fifth;
    }

    /** 该持有记录在本地是否已过期：距最近一次续期开始已满 {@code lease − margin}。 */
    private boolean locallyExpired(Held h, long now) {
        return now - h.startNanos() >= props.lease().toNanos() - localMargin().toNanos();
    }

    /**
     * 当前持有且本地未过期的流（快照）。不加锁：分配线程卡在数据库调用（长 GC、连接挂死）时，
     * 租约一过本地期限这里就不再返回该流，调用方须据此停止处理，不必等下一轮 {@link Listener#lost}。
     */
    public Set<StreamRef> held() {
        return heldTokens().keySet();
    }

    /** 当前持有且本地未过期的流的租约号（快照），后续存档写入以此为栅栏。不加锁，见 {@link #held()}。 */
    public Map<StreamRef, Long> heldTokens() {
        long now = nanoClock.getAsLong();
        Map<StreamRef, Long> out = new LinkedHashMap<>();
        for (Map.Entry<StreamRef, Held> e : held.entrySet()) {
            if (!locallyExpired(e.getValue(), now)) {
                out.put(e.getKey(), e.getValue().token());
            }
        }
        return out;
    }

    /** 存活成员的 instance id，按字典序升序；读取失败时抛出数据访问异常。 */
    public List<String> liveMembers() {
        List<String> list = new ArrayList<>(members.alive(props.memberTtl().toMillis()));
        Collections.sort(list);
        return list;
    }

    /**
     * 主动释放一条本实例持有的流（流处理完成向新 epoch 的交接后调用）。
     * 不通知 {@link Listener#lost}：调用方自己已停止处理；未持有时无操作。
     */
    public synchronized void release(StreamRef ref) {
        Held h = held.remove(ref);
        if (h != null) {
            leases.release(ref.epoch(), ref.index(), instanceId, h.token());
            log.info("Rule stream {}:{} released by instance {}", ref.epoch(), ref.index(), instanceId);
        }
    }

    /**
     * 处理线程自行退出时上报：下一轮放弃以该租约号持有的流，随后按配额重新认领（新的租约号、新的处理线程）。
     *
     * <p>为什么需要：整机卡顿超过本地期限、而分配线程恰好停在一轮续期中途时，处理线程恢复后看到已过期而退出，
     * 分配线程随后却把剩下的流续期成功。没有上报时这些流会一直占着租约，却没有线程在处理。
     *
     * <p>只登记、不加锁：调用方是虚拟线程，不能等分配线程的数据库调用。
     */
    void abandon(StreamRef ref, long token) {
        abandoned.put(ref, token);
    }

    /** 放弃处理线程已退出的流：移出持有、通知 lost、释放租约，本轮即可重新认领。租约号不符（已换过主）的忽略。 */
    private void dropAbandoned() {
        for (Map.Entry<StreamRef, Long> e : new ArrayList<>(abandoned.entrySet())) {
            StreamRef ref = e.getKey();
            abandoned.remove(ref, e.getValue());
            Held h = held.get(ref);
            if (h == null || h.token() != e.getValue()) {
                continue;
            }
            held.remove(ref);
            log.warn("Rule stream {}:{} given up by instance {}: its worker exited on its own (token {})",
                    ref.epoch(), ref.index(), instanceId, h.token());
            notifyLost(ref);
            try {
                leases.release(ref.epoch(), ref.index(), instanceId, h.token());
            } catch (RuntimeException ex) {
                log.warn("Could not release rule stream {}:{} (it expires after {}): {}",
                        ref.epoch(), ref.index(), props.lease(), ex.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- 生命周期

    @Override
    public synchronized void start() {
        if (running || !props.enabled()) {
            return;
        }
        running = true;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rule-stream-allocator");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(this::heartbeatSafely, 0, props.heartbeat().toMillis(), TimeUnit.MILLISECONDS);
        executor.scheduleWithFixedDelay(this::pollSafely, 0, props.poll().toMillis(), TimeUnit.MILLISECONDS);
        log.info("Rule stream allocator started: instance={}, poll={}, heartbeat={}, lease={}",
                instanceId, props.poll(), props.heartbeat(), props.lease());
    }

    @Override
    public void stop() {
        ScheduledExecutorService ex;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            ex = executor;
            executor = null;
        }
        ex.shutdown();
        try {
            if (!ex.awaitTermination(5, TimeUnit.SECONDS)) {
                ex.shutdownNow();
            }
        } catch (InterruptedException e) {
            ex.shutdownNow();
            Thread.currentThread().interrupt();
        }
        shutdownRelease();
    }

    @Override
    public synchronized boolean isRunning() {
        return running;
    }

    /** 晚于流处理组件启动、早于其停止之后才停：流处理先停，再释放租约与成员。 */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    /** 停止时：通知并释放全部租约，删除成员行；任一步失败只记 WARN（租约与成员最终会过期）。 */
    synchronized void shutdownRelease() {
        if (!props.enabled()) {
            return;
        }
        for (Map.Entry<StreamRef, Held> e : new ArrayList<>(held.entrySet())) {
            StreamRef ref = e.getKey();
            notifyLost(ref);
            try {
                leases.release(ref.epoch(), ref.index(), instanceId, e.getValue().token());
            } catch (RuntimeException ex) {
                log.warn("Could not release rule stream {}:{} on shutdown (it expires after {}): {}",
                        ref.epoch(), ref.index(), props.lease(), ex.getMessage());
            }
        }
        held.clear();
        try {
            members.remove(instanceId);
        } catch (RuntimeException ex) {
            log.warn("Could not remove rule runtime member on shutdown (it expires after {}): {}",
                    props.memberTtl(), ex.getMessage());
        }
        log.info("Rule stream allocator stopped: instance={}", instanceId);
    }

    // ---------------------------------------------------------------- 一轮

    private void heartbeatSafely() {
        try {
            heartbeatOnce();
        } catch (Throwable t) {
            log.warn("Rule runtime heartbeat failed: {}", t.toString());
        }
    }

    private void pollSafely() {
        try {
            pollOnce();
        } catch (Throwable t) {
            log.warn("Rule stream allocation round failed: {}", t.toString());
        }
    }

    /** 写一次成员心跳；未启用时不写。 */
    synchronized void heartbeatOnce() {
        if (!props.enabled()) {
            return;
        }
        members.heartbeat(instanceId);
    }

    /**
     * 执行一轮：放弃处理线程已退出的流 → 续期 → 丢弃已不在布局中的流 → 按配额抢占或让出。未启用或尚无布局时只做续期。
     */
    synchronized void pollOnce() {
        if (!props.enabled()) {
            return;
        }
        dropAbandoned();
        if (!renewAll()) {
            return;
        }
        Optional<BusLayout> opt = layout.get();
        if (opt.isEmpty()) {
            return;
        }
        BusLayout l = opt.get();
        dropStreamsOutsideLayout(l);

        List<String> live = liveMembers();
        if (!live.contains(instanceId)) {
            // 本实例心跳尚未落库（刚启动或心跳失败）：不抢占，避免按错误的配额分配
            return;
        }
        long now = System.nanoTime();
        if (!live.equals(lastMembers)) {
            if (!lastMembers.isEmpty()) {
                log.info("Rule runtime members changed: {} -> {}", lastMembers, live);
            }
            lastMembers = live;
            membersSinceNanos = now;
        }

        List<StreamRef> allocatable = allocatable(l);
        Set<StreamRef> allocSet = new HashSet<>(allocatable);
        int quota = Shares.quota(allocatable.size(), live, instanceId);
        List<StreamRef> order = preferenceOrder(l, allocSet);

        int heldCount = (int) held.keySet().stream().filter(allocSet::contains).count();
        if (heldCount < quota) {
            for (StreamRef ref : order) {
                if (heldCount >= quota) {
                    break;
                }
                if (held.containsKey(ref)) {
                    continue;
                }
                long start = nanoClock.getAsLong();
                Long token = leases.claim(ref.epoch(), ref.index(), instanceId, props.lease().toSeconds());
                if (token != null) {
                    held.put(ref, new Held(token, start));
                    heldCount++;
                    log.info("Rule stream {}:{} acquired by instance {} (token {})",
                            ref.epoch(), ref.index(), instanceId, token);
                    notifyAcquired(ref, token);
                }
            }
        } else if (heldCount > quota && now - membersSinceNanos >= rebalanceStable.toNanos()) {
            // 偏好序最靠后的那条先让出：它最可能是别人更想要的
            for (int i = order.size() - 1; i >= 0; i--) {
                StreamRef ref = order.get(i);
                if (held.containsKey(ref)) {
                    yieldStream(ref);
                    break;
                }
            }
        }
    }

    /**
     * 续期全部持有的租约。某条续期失败（被他人认领、过期）立即 lost 并移出持有；
     * 数据库出错时无法确认任何一条，全部 lost 并结束本轮。
     *
     * @return 本轮是否可继续（false = 数据库出错）
     */
    private boolean renewAll() {
        // 先处理本地已过期的流（上一轮卡住过久）：先于对它的任何数据库操作通知 lost，不再续期
        long now = nanoClock.getAsLong();
        for (Map.Entry<StreamRef, Held> e : new ArrayList<>(held.entrySet())) {
            if (locallyExpired(e.getValue(), now)) {
                held.remove(e.getKey());
                log.warn("Rule stream {}:{} lost by instance {} (local lease deadline passed, allocator was stalled)",
                        e.getKey().epoch(), e.getKey().index(), instanceId);
                notifyLost(e.getKey());
            }
        }
        for (Map.Entry<StreamRef, Held> e : new ArrayList<>(held.entrySet())) {
            StreamRef ref = e.getKey();
            boolean ok;
            long start = nanoClock.getAsLong();
            try {
                ok = leases.renew(ref.epoch(), ref.index(), instanceId, e.getValue().token(),
                        props.lease().toSeconds()) > 0;
            } catch (RuntimeException ex) {
                log.warn("Rule stream lease renewal hit a database error, dropping all {} held streams: {}",
                        held.size(), ex.getMessage());
                for (StreamRef r : new ArrayList<>(held.keySet())) {
                    held.remove(r);
                    notifyLost(r);
                }
                return false;
            }
            if (ok) {
                held.put(ref, new Held(e.getValue().token(), start));
            } else {
                held.remove(ref);
                log.warn("Rule stream {}:{} lost by instance {} (lease renewal rejected)",
                        ref.epoch(), ref.index(), instanceId);
                notifyLost(ref);
            }
        }
        return true;
    }

    /**
     * 持有的流若属于布局里既不是当前也不是上一 epoch 的 epoch（旧流已删除），停止处理并释放。
     * 已完成交接的旧流不在此处理：它由流处理组件在交接事务里自己释放（调用 {@link #release}），避免与其交接并发。
     */
    private void dropStreamsOutsideLayout(BusLayout l) {
        for (StreamRef ref : new ArrayList<>(held.keySet())) {
            boolean current = ref.epoch() == l.epoch();
            boolean prev = l.prevEpoch() != null && ref.epoch() == l.prevEpoch();
            if (!current && !prev) {
                yieldStream(ref);
            }
        }
    }

    /** 让出一条流：先通知 lost（停止处理），再释放租约。 */
    private void yieldStream(StreamRef ref) {
        Held h = held.remove(ref);
        if (h == null) {
            return;
        }
        notifyLost(ref);
        try {
            leases.release(ref.epoch(), ref.index(), instanceId, h.token());
        } catch (RuntimeException ex) {
            log.warn("Could not release rule stream {}:{} (it expires after {}): {}",
                    ref.epoch(), ref.index(), props.lease(), ex.getMessage());
        }
        log.info("Rule stream {}:{} yielded by instance {} to rebalance", ref.epoch(), ref.index(), instanceId);
    }

    /**
     * 可分配的流：当前 epoch 全部流 + prevEpoch ≥ 1 时尚未交接的旧流。epoch 0 永不分配。
     * 当前 epoch 为 0（尚未升级到分流布局）时没有可分配的流。
     */
    private List<StreamRef> allocatable(BusLayout l) {
        List<StreamRef> list = new ArrayList<>();
        if (l.epoch() >= 1) {
            for (int i = 0; i < l.streams(); i++) {
                list.add(new StreamRef(l.epoch(), i));
            }
        }
        if (l.epoch() >= 1 && l.prevEpoch() != null && l.prevEpoch() >= 1 && l.prevStreams() != null) {
            Set<Integer> done = new HashSet<>(checkpoints.handedOverIndexes(l.prevEpoch()));
            for (int i = 0; i < l.prevStreams(); i++) {
                if (!done.contains(i)) {
                    list.add(new StreamRef(l.prevEpoch(), i));
                }
            }
        }
        return list;
    }

    /**
     * 本实例对可分配流的偏好顺序。偏好序按「当前 + 上一 epoch 的全部流」的固定全集计算（不随旧流陆续交接而重排），
     * 再滤掉当前不可分配的。
     */
    private List<StreamRef> preferenceOrder(BusLayout l, Set<StreamRef> allocatable) {
        List<StreamRef> universe = new ArrayList<>();
        for (int i = 0; i < l.streams(); i++) {
            universe.add(new StreamRef(l.epoch(), i));
        }
        if (l.prevEpoch() != null && l.prevStreams() != null) {
            for (int i = 0; i < l.prevStreams(); i++) {
                universe.add(new StreamRef(l.prevEpoch(), i));
            }
        }
        List<StreamRef> order = new ArrayList<>();
        for (int idx : Shares.preference(instanceId, universe.size())) {
            StreamRef ref = universe.get(idx);
            if (allocatable.contains(ref)) {
                order.add(ref);
            }
        }
        return order;
    }

    private void notifyAcquired(StreamRef ref, long token) {
        for (Listener l : listeners) {
            try {
                l.acquired(ref, token);
            } catch (RuntimeException e) {
                log.error("Listener failed on acquired {}:{}", ref.epoch(), ref.index(), e);
            }
        }
    }

    private void notifyLost(StreamRef ref) {
        for (Listener l : listeners) {
            try {
                l.lost(ref);
            } catch (RuntimeException e) {
                log.error("Listener failed on lost {}:{}", ref.epoch(), ref.index(), e);
            }
        }
    }

    /** 本进程的实例 id（主机名截断 + 8 位随机），每个进程生成一次。 */
    private static final class ProcessId {
        private static final String ID = create();

        static String get() {
            return ID;
        }

        private static String create() {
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
            String suffix = "-" + UUID.randomUUID().toString().substring(0, 8);
            int max = MAX_ID_LENGTH - suffix.length();
            return (host.length() > max ? host.substring(0, max) : host) + suffix;
        }
    }
}
