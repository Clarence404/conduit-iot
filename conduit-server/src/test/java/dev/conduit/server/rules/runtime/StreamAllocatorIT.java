package dev.conduit.server.rules.runtime;

import dev.conduit.common.bus.BusLayout;
import dev.conduit.server.rules.runtime.StreamAllocator.Listener;
import dev.conduit.server.rules.runtime.StreamAllocator.StreamRef;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 流租约分配的集成测试：多个分配器实例共用同一个 PostgreSQL，假布局，手动逐轮驱动（不启动后台线程）。
 */
class StreamAllocatorIT extends IntegrationTestBase {

    @Autowired
    RuntimeMemberMapper members;
    @Autowired
    StreamLeaseMapper leases;
    @Autowired
    StreamCheckpointMapper checkpoints;

    BusLayout layout;
    final List<StreamAllocator> created = new ArrayList<>();

    @BeforeEach
    void setUp() {
        clean();
        layout = new BusLayout(1, 16, null, null, 0L);
    }

    @AfterEach
    void clean() {
        jdbc.update("delete from rule_stream_lease");
        jdbc.update("delete from rule_runtime_member");
        jdbc.update("delete from rule_stream_checkpoint");
    }

    private static RuleRuntimeProperties props(boolean enabled) {
        return new RuleRuntimeProperties(enabled, Duration.ofSeconds(2), Duration.ofSeconds(5),
                Duration.ofSeconds(15), Duration.ofSeconds(30), 2000, Duration.ofSeconds(5), 50000);
    }

    private StreamAllocator allocator(String id, boolean enabled, Duration stable, Listener listener) {
        Supplier<Optional<BusLayout>> supplier = () -> Optional.of(layout);
        StreamAllocator a = new StreamAllocator(props(enabled), members, leases, checkpoints, supplier, id, stable);
        if (listener != null) {
            a.addListener(listener);
        }
        created.add(a);
        return a;
    }

    private StreamAllocator allocator(String id) {
        return allocator(id, true, Duration.ZERO, null);
    }

    private static void round(StreamAllocator... all) {
        for (StreamAllocator a : all) {
            a.heartbeatOnce();
        }
        for (StreamAllocator a : all) {
            a.pollOnce();
        }
    }

    /** 记录回调的监听器。 */
    static class Recorder implements Listener {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<Long> tokens = new CopyOnWriteArrayList<>();

        @Override
        public void acquired(StreamRef ref, long token) {
            events.add("acquired:" + ref.index());
            tokens.add(token);
        }

        @Override
        public void lost(StreamRef ref) {
            events.add("lost:" + ref.index());
        }
    }

    @Test
    void singleInstanceHoldsAllStreams() {
        Recorder rec = new Recorder();
        StreamAllocator a = allocator("a", true, Duration.ZERO, rec);
        round(a);
        assertThat(a.held()).hasSize(16);
        assertThat(rec.events).hasSize(16).allMatch(e -> e.startsWith("acquired:"));
        assertThat(a.liveMembers()).containsExactly("a");
        // 再来一轮：续期成功、无变化
        round(a);
        assertThat(a.held()).hasSize(16);
        assertThat(rec.events).hasSize(16);
    }

    @Test
    void twoInstancesSplitEvenly() {
        StreamAllocator a = allocator("a");
        StreamAllocator b = allocator("b");
        round(a, b);
        round(a, b);
        assertThat(a.held()).hasSize(8);
        assertThat(b.held()).hasSize(8);
        Set<StreamRef> union = new HashSet<>(a.held());
        union.addAll(b.held());
        assertThat(union).hasSize(16);
    }

    @Test
    void lateJoinerReceivesStreamsAfterIncumbentYields() {
        StreamAllocator a = allocator("a");
        round(a);
        assertThat(a.held()).hasSize(16);
        StreamAllocator b = allocator("b");
        // 成员列表变化后（稳定时长为 0）a 每轮让出一个，b 随即抢到
        for (int i = 0; i < 12; i++) {
            round(a, b);
        }
        assertThat(a.held()).hasSize(8);
        assertThat(b.held()).hasSize(8);
    }

    @Test
    void yieldWaitsForMembersToBeStable() {
        StreamAllocator a = allocator("a", true, Duration.ofHours(1), null);
        round(a);
        StreamAllocator b = allocator("b", true, Duration.ofHours(1), null);
        for (int i = 0; i < 5; i++) {
            round(a, b);
        }
        assertThat(a.held()).hasSize(16);
        assertThat(b.held()).isEmpty();
    }

    @Test
    void deadInstanceStreamsTakenOverWithinLease() {
        StreamAllocator a = allocator("a");
        StreamAllocator b = allocator("b");
        round(a, b);
        round(a, b);
        assertThat(b.held()).hasSize(8);
        // a 失联：心跳过期、租约到期
        jdbc.update("update rule_runtime_member set heartbeat_at = now() - interval '1 minute' where instance_id = 'a'");
        jdbc.update("update rule_stream_lease set lease_until = now() - interval '1 second' where owner = 'a'");
        round(b);
        assertThat(b.held()).hasSize(16);
        assertThat(b.liveMembers()).containsExactly("b");
    }

    @Test
    void renewFailureFiresLost() {
        Recorder rec = new Recorder();
        StreamAllocator a = allocator("a", true, Duration.ZERO, rec);
        round(a);
        StreamRef victim = a.held().iterator().next();
        // 他人认领了这条流（owner 与 token 都变）
        jdbc.update("update rule_stream_lease set owner = 'other', lease_token = lease_token + 1 "
                + "where epoch = ? and stream_index = ?", victim.epoch(), victim.index());
        a.pollOnce();
        assertThat(rec.events).contains("lost:" + victim.index());
        assertThat(a.held()).hasSize(15).doesNotContain(victim);
    }

    @Test
    void tokenIncrementsOnEveryClaim() {
        Recorder rec = new Recorder();
        StreamAllocator a = allocator("a", true, Duration.ZERO, rec);
        round(a);
        StreamRef ref = a.held().iterator().next();
        long first = a.heldTokens().get(ref);
        // 租约过期（续期被拒）：先 lost，同一轮内再次认领，token 递增
        jdbc.update("update rule_stream_lease set lease_until = now() - interval '1 second' "
                + "where epoch = ? and stream_index = ?", ref.epoch(), ref.index());
        a.pollOnce();
        long second = a.heldTokens().get(ref);
        assertThat(second).isEqualTo(first + 1);
        int lostAt = rec.events.indexOf("lost:" + ref.index());
        int reacquiredAt = rec.events.lastIndexOf("acquired:" + ref.index());
        assertThat(lostAt).isGreaterThanOrEqualTo(0).isLessThan(reacquiredAt);
        // 主动释放后再认领，仍然递增
        a.release(ref);
        a.pollOnce();
        assertThat(a.heldTokens().get(ref)).isEqualTo(second + 1);
    }

    @Test
    void lockAndCheckValidatesOwnerAndToken() {
        StreamAllocator a = allocator("a");
        round(a);
        StreamRef ref = a.held().iterator().next();
        long token = a.heldTokens().get(ref);
        assertThat(inTx(() -> leases.lockAndCheck(ref.epoch(), ref.index(), "a", token))).isTrue();
        assertThat(inTx(() -> leases.lockAndCheck(ref.epoch(), ref.index(), "a", token + 1))).isFalse();
        assertThat(inTx(() -> leases.lockAndCheck(ref.epoch(), ref.index(), "b", token))).isFalse();
    }

    private <T> T inTx(Supplier<T> body) {
        return new org.springframework.transaction.support.TransactionTemplate(txManager).execute(s -> body.get());
    }

    @Autowired
    org.springframework.transaction.PlatformTransactionManager txManager;

    @Test
    void handedOverOldStreamsNotAllocated() {
        layout = new BusLayout(2, 4, 1L, 4, 0L);
        jdbc.update("insert into rule_stream_checkpoint (epoch, stream_index, resume_id, handed_over, updated_at) "
                + "values (1, 0, '0-0', true, now()), (1, 1, '0-0', true, now()), (1, 2, '0-0', false, now())");
        StreamAllocator a = allocator("a");
        round(a);
        Set<StreamRef> expected = new HashSet<>();
        for (int i = 0; i < 4; i++) {
            expected.add(new StreamRef(2, i));
        }
        expected.add(new StreamRef(1, 2));
        expected.add(new StreamRef(1, 3));
        assertThat(a.held()).isEqualTo(expected);
    }

    @Test
    void legacyEpochZeroIsNeverAllocated() {
        layout = new BusLayout(1, 4, 0L, 1, 0L);
        StreamAllocator a = allocator("a");
        round(a);
        assertThat(a.held()).hasSize(4).allMatch(r -> r.epoch() == 1);
    }

    @Test
    void disabledInstanceDoesNotJoin() {
        StreamAllocator a = allocator("a", false, Duration.ZERO, null);
        a.start();
        round(a);
        assertThat(a.isRunning()).isFalse();
        assertThat(a.held()).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from rule_runtime_member", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from rule_stream_lease", Integer.class)).isZero();
    }

    @Test
    void stopReleasesLeases() {
        Recorder rec = new Recorder();
        StreamAllocator a = allocator("a", true, Duration.ZERO, rec);
        a.start();
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> a.held().size() == 16);
        a.stop();
        assertThat(a.held()).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from rule_stream_lease where owner is not null "
                + "or lease_until is not null", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from rule_runtime_member", Integer.class)).isZero();
        assertThat(rec.events.stream().filter(e -> e.startsWith("lost:")).count()).isEqualTo(16);
    }

    @Test
    void stalledAllocatorDropsStreamsAfterLocalDeadlineAndFiresLostNextRound() {
        // lease 30s、heartbeat 5s -> margin 6s，本地期限 24s
        AtomicLong clock = new AtomicLong(0);
        Recorder rec = new Recorder();
        StreamAllocator a = new StreamAllocator(props(true), members, leases, checkpoints,
                () -> Optional.of(layout), "a", Duration.ZERO, clock::get);
        a.addListener(rec);
        created.add(a);
        round(a);
        assertThat(a.held()).hasSize(16);

        clock.set(TimeUnit.SECONDS.toNanos(23));
        assertThat(a.held()).hasSize(16);
        clock.set(TimeUnit.SECONDS.toNanos(24));
        // 分配线程没有再跑：held() 也已不返回这些流
        assertThat(a.held()).isEmpty();
        assertThat(a.heldTokens()).isEmpty();
        assertThat(rec.events.stream().filter(e -> e.startsWith("lost:"))).isEmpty();

        // 下一轮：先于一切其他操作通知 lost（数据库里的租约仍有效，所以本轮不会立刻重新认领）
        a.pollOnce();
        assertThat(rec.events.stream().filter(e -> e.startsWith("lost:")).count()).isEqualTo(16);
        assertThat(a.held()).isEmpty();
    }

    @Test
    void heldDoesNotBlockWhileRoundIsInDatabaseCall() throws Exception {
        CountDownLatch inRenew = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean block = new AtomicBoolean(false);
        StreamLeaseMapper slow = (StreamLeaseMapper) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{StreamLeaseMapper.class}, (proxy, method, args) -> {
                    if (method.getName().equals("renew") && block.get()) {
                        inRenew.countDown();
                        release.await(30, TimeUnit.SECONDS);
                    }
                    if (method.isDefault()) {
                        return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    try {
                        return method.invoke(leases, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        StreamAllocator a = new StreamAllocator(props(true), members, slow, checkpoints,
                () -> Optional.of(layout), "a", Duration.ZERO);
        created.add(a);
        round(a);
        block.set(true);
        Thread t = new Thread(a::pollOnce);
        t.start();
        try {
            assertThat(inRenew.await(10, TimeUnit.SECONDS)).isTrue();
            // 分配线程持有锁并卡在 renew 中：读取必须立刻返回
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                assertThat(a.held()).hasSize(16);
                assertThat(a.heldTokens()).hasSize(16);
            });
        } finally {
            release.countDown();
            t.join(10_000);
        }
    }

    /**
     * 续期进行到一半时整机卡住超过本地期限（2026-12-25 实测）：处理线程恢复后看到已过期而退出，
     * 分配器随后把剩下的流续期成功。没有放弃机制时这些流一直占着租约却没有线程处理。
     */
    @Test
    void streamsWhoseWorkersGaveUpDuringAStalledRenewalAreClaimedAgain() {
        AtomicLong clock = new AtomicLong(0);
        AtomicBoolean stall = new AtomicBoolean(false);
        Recorder rec = new Recorder();
        List<StreamAllocator> self = new ArrayList<>();
        StreamLeaseMapper stalling = (StreamLeaseMapper) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{StreamLeaseMapper.class}, (proxy, method, args) -> {
                    if (method.getName().equals("renew") && stall.compareAndSet(true, false)) {
                        java.util.Map<StreamRef, Long> before = self.get(0).heldTokens();
                        clock.addAndGet(TimeUnit.SECONDS.toNanos(25));
                        // 全部处理线程此刻都看到本地已过期，自行退出
                        assertThat(self.get(0).heldTokens()).isEmpty();
                        before.forEach((ref, token) -> self.get(0).abandon(ref, token));
                    }
                    if (method.isDefault()) {
                        return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                    }
                    try {
                        return method.invoke(leases, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        StreamAllocator a = new StreamAllocator(props(true), members, stalling, checkpoints,
                () -> Optional.of(layout), "a", Duration.ZERO, clock::get);
        self.add(a);
        a.addListener(rec);
        created.add(a);
        round(a);
        assertThat(a.held()).hasSize(16);
        rec.events.clear();

        stall.set(true);
        round(a);
        round(a);

        assertThat(a.held()).hasSize(16);
        assertThat(rec.events.stream().filter(e -> e.startsWith("acquired:")).distinct().count())
                .as("每条流都重新认领，处理线程重新启动").isEqualTo(16);
        assertThat(a.heldTokens().values()).as("新的租约号").allMatch(t -> t == 2L);
    }

    @Test
    void abandonWithAnOldTokenDoesNothing() {
        StreamAllocator a = allocator("a");
        round(a);
        a.abandon(new StreamRef(1, 0), 99);
        round(a);
        assertThat(a.heldTokens()).hasSize(16).containsEntry(new StreamRef(1, 0), 1L);
    }
}
