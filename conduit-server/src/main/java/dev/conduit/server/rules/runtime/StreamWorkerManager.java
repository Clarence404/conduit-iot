package dev.conduit.server.rules.runtime;

import dev.conduit.server.bus.BusLayoutService;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 按流租约启停处理线程（spec 6）：实现 {@link StreamAllocator.Listener}，抢到一条流即为它起一个 {@link StreamWorker}
 * 虚拟线程，失去即通知该线程立即放弃（不写存档）。回调在分配线程上执行，这里只登记与发信号，从不等待处理线程。
 *
 * <p>生命周期阶段 {@code Integer.MAX_VALUE - 50}，高于分配器（{@code MAX_VALUE - 100}）：晚于分配器启动（启动前收到的
 * {@code acquired} 先登记，启动时一并开始），早于它停止——停止时各处理线程处理完当前批、尝试最后一次带栅栏的存档后退出，
 * 之后分配器才释放租约。epoch 0（旧单流）从不处理。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StreamWorkerManager implements StreamAllocator.Listener, SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(StreamWorkerManager.class);

    /** 读到空时的休眠时长（读不阻塞，见 {@link StreamReader}）。 */
    static final Duration IDLE_WAIT = Duration.ofMillis(200);
    /** 停止时等待全部处理线程退出的上限。 */
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(15);

    private final StreamWorker.Context ctx;
    private final Map<StreamRef, StreamWorker> workers = new LinkedHashMap<>();
    private final Map<StreamWorker, Thread> threads = new LinkedHashMap<>();
    private boolean running;

    /** Spring 装配：向分配器登记为监听器，布局与封口取自布局服务，租约视图取自分配器的本地持有表。 */
    @Autowired
    public StreamWorkerManager(StreamAllocator allocator, RuleRuntimeProperties props, StreamReader reader,
                               RuntimeDecoder decoder, CheckpointStore store, ProcessorRegistry registry,
                               BusLayoutService layout, RuleRuntimeMetrics metrics, ObjectProvider<CheckpointTap> tap) {
        this(new StreamWorker.Context(props, reader, decoder, store, registry, layout::layout, layout::isSealed,
                        leaseView(allocator), metrics, System::currentTimeMillis, IDLE_WAIT,
                        tap.getIfAvailable(() -> CheckpointTap.NONE)),
                allocator::addListener);
    }

    /** 测试装配：上下文直接给出，register 用于登记监听器。 */
    StreamWorkerManager(StreamWorker.Context ctx, Consumer<StreamAllocator.Listener> register) {
        this.ctx = ctx;
        register.accept(this);
    }

    /** 分配器支撑的租约视图：持有判断读本地持有表（不访问数据库），释放委托分配器。 */
    static StreamWorker.LeaseView leaseView(StreamAllocator allocator) {
        return new StreamWorker.LeaseView() {
            @Override
            public boolean holds(StreamRef ref, long token) {
                return Objects.equals(allocator.heldTokens().get(ref), token);
            }

            @Override
            public void release(StreamRef ref) {
                allocator.release(ref);
            }

            @Override
            public void abandon(StreamRef ref, long token) {
                allocator.abandon(ref, token);
            }
        };
    }

    @Override
    public synchronized void acquired(StreamRef ref, long token) {
        if (ref.epoch() < 1) {
            log.warn("Ignoring rule stream {}:{}: epoch 0 is never processed", ref.epoch(), ref.index());
            return;
        }
        StreamWorker previous = workers.remove(ref);
        if (previous != null) {
            previous.requestStop(true);
        }
        StreamWorker[] self = new StreamWorker[1];
        self[0] = new StreamWorker(ref, token, ctx, () -> exited(self[0]));
        workers.put(ref, self[0]);
        if (running) {
            launch(self[0]);
        }
    }

    @Override
    public synchronized void lost(StreamRef ref) {
        StreamWorker w = workers.remove(ref);
        if (w != null) {
            w.requestStop(true);
        }
    }

    /** 当前登记的流（含尚未启动与正在退出的）。 */
    public synchronized Set<StreamRef> activeStreams() {
        return Set.copyOf(workers.keySet());
    }

    private void launch(StreamWorker w) {
        Thread t = Thread.ofVirtual().name("rule-stream-" + w.ref().epoch() + "-" + w.ref().index()).unstarted(w);
        threads.put(w, t);
        t.start();
    }

    /** 处理线程结束：移出登记（只移除它自己，同一条流可能已换成新的处理线程）。 */
    private synchronized void exited(StreamWorker w) {
        workers.remove(w.ref(), w);
        threads.remove(w);
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        for (StreamWorker w : workers.values()) {
            if (!threads.containsKey(w) && !w.finished()) {
                launch(w);
            }
        }
        log.info("Rules runtime stream workers started ({} stream(s) pending)", workers.size());
    }

    @Override
    public void stop() {
        List<Thread> toJoin;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            for (StreamWorker w : workers.values()) {
                w.requestStop(false);
            }
            toJoin = new ArrayList<>(threads.values());
        }
        long deadline = System.nanoTime() + STOP_TIMEOUT.toNanos();
        int stuck = 0;
        for (Thread t : toJoin) {
            long left = deadline - System.nanoTime();
            try {
                if (left <= 0 || !t.join(Duration.ofNanos(left))) {
                    stuck++;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (stuck > 0) {
            log.warn("{} rule stream worker(s) did not stop within {}; their leases are released anyway", stuck,
                    STOP_TIMEOUT);
        }
        log.info("Rules runtime stream workers stopped");
    }

    @Override
    public synchronized boolean isRunning() {
        return running;
    }

    /** 高于分配器：后启动、先停止。 */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 50;
    }
}
