package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

/**
 * 处理线程管理器的单元测试：生命周期阶段晚于分配器、epoch 0 不处理、启动前收到的流在启动时开始、失去的流被移出。
 */
class StreamWorkerManagerTest {

    final AtomicBoolean holding = new AtomicBoolean(true);
    final List<StreamAllocator.Listener> registered = new ArrayList<>();
    final List<String> abandoned = new java.util.concurrent.CopyOnWriteArrayList<>();

    private StreamWorkerManager manager() {
        return manager(Duration.ofMillis(50));
    }

    private StreamWorkerManager manager(Duration poll) {
        RuleRuntimeProperties props = new RuleRuntimeProperties(true, poll, Duration.ofSeconds(5),
                Duration.ofSeconds(15), Duration.ofSeconds(30), 10, Duration.ofSeconds(5), 100);
        StreamWorker.LeaseView view = new StreamWorker.LeaseView() {
            @Override
            public boolean holds(StreamRef ref, long token) {
                return holding.get();
            }

            @Override
            public void release(StreamRef ref) {
            }

            @Override
            public void abandon(StreamRef ref, long token) {
                abandoned.add(ref.index() + ":" + token);
            }
        };
        // 布局尚未读到：处理线程停在就绪等待里，不触碰存储
        StreamWorker.Context ctx = new StreamWorker.Context(props, mock(StreamReader.class), mock(RuntimeDecoder.class),
                mock(CheckpointStore.class), new ProcessorRegistry(List.of()), Optional::<BusLayout>empty, e -> false,
                view, new RuleRuntimeMetrics(new SimpleMeterRegistry()), System::currentTimeMillis, Duration.ofMillis(10));
        return new StreamWorkerManager(ctx, registered::add);
    }

    @Test
    void phaseStopsBeforeAllocator() {
        StreamWorkerManager m = manager();
        assertThat(m.getPhase()).isGreaterThan(Integer.MAX_VALUE - 100);
        assertThat(registered).containsExactly(m);
    }

    @Test
    void epochZeroIsIgnored() {
        StreamWorkerManager m = manager();
        m.start();
        m.acquired(new StreamRef(0, 0), 1);
        assertThat(m.activeStreams()).isEmpty();
        m.stop();
    }

    @Test
    void streamsAcquiredBeforeStartBeginOnStartAndLostOnesAreRemoved() {
        StreamWorkerManager m = manager();
        StreamRef a = new StreamRef(1, 0);
        StreamRef b = new StreamRef(1, 1);
        m.acquired(a, 1);
        m.acquired(b, 1);
        assertThat(m.activeStreams()).containsExactlyInAnyOrder(a, b);
        m.start();
        m.lost(a);
        assertThat(m.activeStreams()).containsExactly(b);
        // 不再持有：处理线程自行退出并移出登记
        holding.set(false);
        await().atMost(Duration.ofSeconds(5)).until(() -> m.activeStreams().isEmpty());
        m.stop();
        assertThat(m.isRunning()).isFalse();
    }

    /** 处理线程自己退出（本地租约过期）必须告诉分配器放弃租约；被要求停止的不用，分配器已经知道。 */
    @Test
    void workerExitingOnItsOwnAbandonsTheLease() {
        StreamWorkerManager m = manager();
        m.start();
        m.acquired(new StreamRef(1, 0), 7);
        m.acquired(new StreamRef(1, 1), 8);
        m.lost(new StreamRef(1, 1));
        holding.set(false);
        await().atMost(Duration.ofSeconds(5)).until(() -> m.activeStreams().isEmpty());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(abandoned).containsExactly("0:7"));
        m.stop();
    }

    /**
     * 大量空闲处理线程（虚拟线程）停在等待里时，不能占住载体线程：JDK 21 上 synchronized + Object.wait 会钉住载体，
     * 等待的线程数超过调度器上限（256）后，其他虚拟线程（如入库流水线）得不到载体。
     * 这里让 400 条流都停在 30 秒的就绪等待里，另起一个虚拟线程必须在 2 秒内跑完；停止也必须及时唤醒全部等待。
     */
    @Test
    void idleWorkersDoNotPinCarrierThreads() throws InterruptedException {
        StreamWorkerManager m = manager(Duration.ofSeconds(30));
        m.start();
        for (int i = 0; i < 400; i++) {
            m.acquired(new StreamRef(1, i), 1);
        }
        Thread.sleep(500);
        CountDownLatch ran = new CountDownLatch(1);
        Thread.ofVirtual().start(ran::countDown);
        boolean progressed = ran.await(2, TimeUnit.SECONDS);
        long stopStarted = System.nanoTime();
        m.stop();
        holding.set(false);
        assertThat(progressed).as("空闲处理线程不应占住全部载体线程").isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> m.activeStreams().isEmpty());
        assertThat(Duration.ofNanos(System.nanoTime() - stopStarted)).as("停止唤醒等待，不等满 30 秒")
                .isLessThan(Duration.ofSeconds(10));
    }
}
