package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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

    private StreamWorkerManager manager() {
        RuleRuntimeProperties props = new RuleRuntimeProperties(true, Duration.ofMillis(50), Duration.ofSeconds(5),
                Duration.ofSeconds(15), Duration.ofSeconds(30), 10, Duration.ofSeconds(5), 100);
        StreamWorker.LeaseView view = new StreamWorker.LeaseView() {
            @Override
            public boolean holds(StreamRef ref, long token) {
                return holding.get();
            }

            @Override
            public void release(StreamRef ref) {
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
}
