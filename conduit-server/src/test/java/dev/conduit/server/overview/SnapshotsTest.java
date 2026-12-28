package dev.conduit.server.overview;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 首页共用快照：同时到来的请求只读一次，之后直接给现成的；没人用就不再读；读取失败不留下坏数据。 */
class SnapshotsTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final Clock clock = mock(Clock.class);
    private final Snapshots snapshots;
    private final AtomicInteger loads = new AtomicInteger();

    SnapshotsTest() {
        when(clock.millis()).thenAnswer(i -> now.get());
        snapshots = new Snapshots(clock);
    }

    @AfterEach
    void close() {
        snapshots.destroy();
    }

    private int get() {
        return snapshots.get("k", loads::incrementAndGet);
    }

    @Test
    void concurrentRequestsShareOneLoad() {
        CountDownLatch gate = new CountDownLatch(1);
        List<CompletableFuture<Integer>> calls = IntStream.range(0, 8).mapToObj(i -> CompletableFuture.supplyAsync(
                () -> snapshots.get("slow", () -> {
                    try {
                        gate.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    return loads.incrementAndGet();
                }))).toList();
        gate.countDown();
        assertThat(calls).allSatisfy(c -> assertThat(c.join()).isEqualTo(1));
    }

    @Test
    void servesTheCachedValueAndRefreshesWhileInUse() {
        assertThat(get()).isEqualTo(1);
        now.addAndGet(20_000);
        assertThat(get()).isEqualTo(1);
        snapshots.refresh();
        assertThat(get()).isEqualTo(2);

        // 后台一直没读成功，太旧了就当场读
        now.addAndGet(Snapshots.MAX_AGE_MILLIS + 1);
        assertThat(get()).isEqualTo(3);

        // 没人用了就不再读
        now.addAndGet(Snapshots.IDLE_MILLIS + 1);
        snapshots.refresh();
        assertThat(loads).hasValue(3);
    }

    @Test
    void failuresReachTheCallerAndAreRetried() {
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> snapshots.get("bad", () -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("down");
            }
            return "ok";
        })).isInstanceOf(IllegalStateException.class).hasMessage("down");
        assertThat(snapshots.<String>get("bad", () -> "unused")).isEqualTo("ok");
    }
}
