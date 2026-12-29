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

    /** 首次读取进行中，后台重读不再读同一份。 */
    @Test
    void refreshSkipsAnEntryThatIsStillLoading() {
        CountDownLatch gate = new CountDownLatch(1);
        snapshots.warm("slow", () -> {
            int n = loads.incrementAndGet();
            try {
                gate.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return n;
        });
        CompletableFuture<Void> refresh = CompletableFuture.runAsync(snapshots::refresh);
        try {
            assertThat(refresh).succeedsWithin(java.time.Duration.ofSeconds(5));
        } finally {
            gate.countDown();
        }
        assertThat(snapshots.<Integer>get("slow", loads::incrementAndGet)).isEqualTo(1);
        assertThat(loads).hasValue(1);
    }

    @Test
    void servesTheCachedValueAndRefreshesWhileInUse() {
        assertThat(get()).isEqualTo(1);
        now.addAndGet(20_000);
        assertThat(get()).isEqualTo(1);
        snapshots.refresh();
        assertThat(get()).isEqualTo(2);

        // 旧了先给旧的，同时在后台重读
        now.addAndGet(Snapshots.STALE_MILLIS + 1);
        assertThat(get()).isEqualTo(2);
        org.awaitility.Awaitility.await().until(() -> get() == 3);

        // 后台一直没读成功，太旧了就当场读
        now.addAndGet(Snapshots.MAX_AGE_MILLIS + 1);
        assertThat(get()).isEqualTo(4);
    }

    /** 没人用时隔久些重读，回来的人直接拿到数据；只保留最近用过的几份。 */
    @Test
    void idleEntriesAreRefreshedLessOftenAndOnlyTheLatestAreKept() {
        for (int i = 0; i < Snapshots.KEEP_IDLE + 1; i++) {
            now.incrementAndGet();
            snapshots.get("t" + i, loads::incrementAndGet);
        }
        int first = Snapshots.KEEP_IDLE + 1;
        now.addAndGet(Snapshots.IDLE_MILLIS + 1);
        snapshots.refresh();
        assertThat(loads).hasValue(first + Snapshots.KEEP_IDLE);
        now.addAndGet(Snapshots.IDLE_REFRESH_MILLIS - 1);
        snapshots.refresh();
        assertThat(loads).hasValue(first + Snapshots.KEEP_IDLE);
        now.addAndGet(1);
        snapshots.refresh();
        assertThat(loads).hasValue(first + 2 * Snapshots.KEEP_IDLE);
    }

    @Test
    void warmUpLoadsOnceAndTheRequestUsesIt() {
        snapshots.warm("k", loads::incrementAndGet);
        assertThat(get()).isEqualTo(1);
        // 已有可用的，不再读
        snapshots.warm("k", loads::incrementAndGet);
        assertThat(get()).isEqualTo(1);

        // 预读失败不抛给调用方，取用时重新读
        AtomicInteger calls = new AtomicInteger();
        java.util.function.Supplier<String> flaky = () -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("down");
            }
            return "ok";
        };
        snapshots.warm("flaky", flaky);
        org.awaitility.Awaitility.await().untilAsserted(() -> assertThat(calls).hasValue(1));
        org.awaitility.Awaitility.await().ignoreExceptions().until(() -> snapshots.get("flaky", flaky).equals("ok"));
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
