package dev.conduit.server.replay;

import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 重放任务表的存取集成测试（分布式部署 spec 6.5）：同一时刻只有一个 RUNNING、并发认领只有一个成功、
 * 租约过期后可被他人认领、非持有者不能续期、失去租约后写进度被拒且不计数。
 * 上下文中的 {@link ReplayRunner} 会周期认领 RUNNING 任务，测试期间先停掉，结束后恢复，避免它抢走测试插入的任务。
 */
class ReplayJobStoreIT extends IntegrationTestBase {

    private static final long FROM = 1760400000000L;
    private static final long TO = FROM + 60_000;
    private static final Duration LEASE = Duration.ofSeconds(30);

    @Autowired
    ReplayJobStore store;

    @Autowired
    ReplayRunner contextRunner;

    @BeforeEach
    void setUp() {
        contextRunner.stop();
        jdbc.update("delete from telemetry_replay_job");
    }

    @AfterEach
    void tearDown() {
        jdbc.update("delete from telemetry_replay_job");
        contextRunner.start();
    }

    @Test
    void secondRunningInsertIsRejected() {
        Instant now = Instant.now();
        Optional<ReplayJob> first = store.insertRunning(FROM, TO, "sysadmin", now);
        Optional<ReplayJob> second = store.insertRunning(FROM, TO, "sysadmin", now);

        assertThat(first).isPresent();
        assertThat(first.get().getState()).isEqualTo(ReplayState.RUNNING);
        assertThat(first.get().getScanned()).isZero();
        assertThat(second).isEmpty();
        assertThat(store.latest()).map(ReplayJob::getId).contains(first.get().getId());
    }

    @Test
    void onlyOneOfTwoClaimersGetsTheLease() throws Exception {
        store.insertRunning(FROM, TO, "sysadmin", Instant.now()).orElseThrow();
        Instant now = Instant.now();
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Optional<ReplayJob>>> results = new ArrayList<>();
            for (String owner : List.of("owner-a", "owner-b")) {
                Callable<Optional<ReplayJob>> claim = () -> {
                    go.await();
                    return store.claim(owner, now, LEASE);
                };
                results.add(pool.submit(claim));
            }
            go.countDown();
            long present = 0;
            for (Future<Optional<ReplayJob>> f : results) {
                if (f.get().isPresent()) {
                    present++;
                }
            }
            assertThat(present).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiredLeaseIsClaimableByAnother() {
        Instant now = Instant.now();
        long id = store.insertRunning(FROM, TO, "sysadmin", now).orElseThrow().getId();
        assertThat(store.claim("owner-a", now, Duration.ofSeconds(1))).isPresent();

        // 租约未过期时他人认领不到。
        assertThat(store.claim("owner-b", now.plusMillis(500), LEASE)).isEmpty();

        Optional<ReplayJob> taken = store.claim("owner-b", now.plusSeconds(2), LEASE);
        assertThat(taken).isPresent();
        assertThat(taken.get().getId()).isEqualTo(id);
        assertThat(taken.get().getLeaseOwner()).isEqualTo("owner-b");
    }

    @Test
    void renewByNonOwnerFails() {
        Instant now = Instant.now();
        long id = store.insertRunning(FROM, TO, "sysadmin", now).orElseThrow().getId();
        store.claim("owner-a", now, LEASE).orElseThrow();

        assertThat(store.renew(id, "owner-b", now, LEASE)).isFalse();
        assertThat(store.renew(id, "owner-a", now, LEASE)).isTrue();
    }

    @Test
    void saveProgressAfterLosingLeaseReturnsFalseAndDoesNotCount() {
        Instant now = Instant.now();
        long id = store.insertRunning(FROM, TO, "sysadmin", now).orElseThrow().getId();
        store.claim("owner-a", now, Duration.ofSeconds(1)).orElseThrow();
        assertThat(store.saveProgress(id, "owner-a", Map.of("s", FROM + "-3"), 4, 2, 1, 1)).isTrue();

        store.claim("owner-b", now.plusSeconds(2), LEASE).orElseThrow();

        assertThat(store.saveProgress(id, "owner-a", Map.of("s", FROM + "-9"), 10, 10, 0, 0)).isFalse();
        assertThat(store.finish(id, "owner-a", ReplayState.SUCCEEDED, null, now)).isFalse();
        ReplayJob job = store.latest().orElseThrow();
        assertThat(job.cursorMap()).containsEntry("s", FROM + "-3");
        assertThat(job.getScanned()).isEqualTo(4);
        assertThat(job.getWritten()).isEqualTo(2);
        assertThat(job.getSkipped()).isEqualTo(1);
        assertThat(job.getRejected()).isEqualTo(1);
        assertThat(job.getState()).isEqualTo(ReplayState.RUNNING);

        assertThat(store.saveProgress(id, "owner-b", Map.of("s", FROM + "-9"), 6, 6, 0, 0)).isTrue();
        assertThat(store.finish(id, "owner-b", ReplayState.SUCCEEDED, null, now.plusSeconds(3))).isTrue();
        ReplayJob done = store.latest().orElseThrow();
        assertThat(done.getScanned()).isEqualTo(10);
        assertThat(done.getState()).isEqualTo(ReplayState.SUCCEEDED);
        assertThat(done.getFinishedAt()).isNotNull();
    }

    @Test
    void cancelOnlyTouchesARunningJob() {
        assertThat(store.requestCancel()).isFalse();
        Instant now = Instant.now();
        long id = store.insertRunning(FROM, TO, "sysadmin", now).orElseThrow().getId();
        assertThat(store.isCancelRequested(id)).isFalse();

        assertThat(store.requestCancel()).isTrue();
        assertThat(store.isCancelRequested(id)).isTrue();
        assertThat(store.latest().orElseThrow().getState()).isEqualTo(ReplayState.RUNNING);
    }
}
