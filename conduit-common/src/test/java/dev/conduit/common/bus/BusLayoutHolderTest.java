package dev.conduit.common.bus;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link BusLayoutHolder} 单元测试（假 store）：切换后等旧 epoch 的调用全部返回才报告「已切换」，
 * 读失败沿用旧布局，切换后新开始的调用用新布局，没有 reporter 时从不报告。
 */
class BusLayoutHolderTest {

    private static final BusLayout E1 = new BusLayout(1, 2, null, null, 1L);
    private static final BusLayout E2 = new BusLayout(2, 4, 1L, 2, 2L);

    /** 假 store：read 返回当前设置的布局或抛出设置的异常；记录 markSwitched 调用，可令其失败。 */
    static final class FakeStore implements BusLayoutStore {
        volatile BusLayout layout;
        volatile RuntimeException readFailure;
        volatile RuntimeException markFailure;
        final List<String> marks = new CopyOnWriteArrayList<>();

        @Override
        public Optional<BusLayout> read() {
            if (readFailure != null) {
                throw readFailure;
            }
            return Optional.ofNullable(layout);
        }

        @Override
        public void markSwitched(long epoch, String instanceId) {
            if (markFailure != null) {
                throw markFailure;
            }
            marks.add(epoch + ":" + instanceId);
        }

        @Override
        public BusLayout initIfAbsent(int streams, boolean upgrading) {
            throw new UnsupportedOperationException();
        }

        @Override
        public BusLayout switchTo(int newStreams) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Set<String> switchedMembers(long epoch) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<String> liveTransportMembers() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Long> sealedAt(long prevEpoch) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void seal(long prevEpoch) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void clearPrev(long expectedPrevEpoch) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long redisTimeMillis() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean exists(String key) {
            throw new UnsupportedOperationException();
        }
    }

    private final FakeStore store = new FakeStore();
    private final BusLayoutHolder holder = new BusLayoutHolder(store);

    @Test
    void startsWithoutLayout() {
        assertThat(holder.current()).isEmpty();
        try (BusLayoutHolder.Lease lease = holder.begin()) {
            assertThat(lease.layout()).isEmpty();
        }
    }

    @Test
    void switchWaitsForInflightOfOldEpoch() {
        store.layout = E1;
        holder.refresh("t1");
        assertThat(store.marks).containsExactly("1:t1");

        BusLayoutHolder.Lease old = holder.begin();
        store.layout = E2;
        holder.refresh("t1");
        assertThat(holder.current()).contains(E2);
        assertThat(store.marks).as("旧 epoch 的调用未返回，不得报告").containsExactly("1:t1");

        holder.refresh("t1");
        assertThat(store.marks).containsExactly("1:t1");

        old.close();
        holder.refresh("t1");
        assertThat(store.marks).containsExactly("1:t1", "2:t1");

        holder.refresh("t1");
        assertThat(store.marks).as("切换未封口（有 prevEpoch）期间每次刷新都续报，防集合过期")
                .containsExactly("1:t1", "2:t1", "2:t1");
    }

    @Test
    void leaseWithoutLayoutBlocksFirstReport() {
        BusLayoutHolder.Lease legacy = holder.begin();
        store.layout = E1;
        holder.refresh("t1");
        assertThat(store.marks).isEmpty();
        legacy.close();
        legacy.close(); // 重复关闭无副作用
        holder.refresh("t1");
        assertThat(store.marks).containsExactly("1:t1");
    }

    @Test
    void leaseOfNewEpochDoesNotBlockReport() {
        store.layout = E1;
        holder.refresh("t1");
        store.layout = E2;
        holder.refresh("t1");
        try (BusLayoutHolder.Lease fresh = holder.begin()) {
            assertThat(fresh.layout()).contains(E2);
            holder.refresh("t1");
            assertThat(store.marks).as("新 epoch 的调用不挡续报").containsExactly("1:t1", "2:t1", "2:t1");
        }
    }

    @Test
    void markFailureIsRetriedOnNextRefresh() {
        store.layout = E1;
        store.markFailure = new IllegalStateException("redis down");
        holder.refresh("t1");
        assertThat(store.marks).isEmpty();
        store.markFailure = null;
        holder.refresh("t1");
        assertThat(store.marks).containsExactly("1:t1");
    }

    @Test
    void readFailureKeepsLastLayout() {
        store.layout = E1;
        holder.refresh("t1");
        store.readFailure = new IllegalStateException("redis down");

        holder.refresh("t1");

        assertThat(holder.current()).contains(E1);
        try (BusLayoutHolder.Lease lease = holder.begin()) {
            assertThat(lease.layout()).contains(E1);
        }
    }

    @Test
    void missingLayoutAfterOneWasSeenKeepsLastLayout() {
        store.layout = E1;
        holder.refresh("t1");
        store.layout = null;
        holder.refresh("t1");
        assertThat(holder.current()).contains(E1);
    }

    @Test
    void newCallsAfterSwitchUseNewLayout() {
        store.layout = E1;
        holder.refresh(null);
        BusLayoutHolder.Lease before = holder.begin();

        store.layout = E2;
        holder.refresh(null);
        BusLayoutHolder.Lease after = holder.begin();

        assertThat(before.layout()).contains(E1);
        assertThat(after.layout()).contains(E2);
        before.close();
        after.close();
    }

    @Test
    void sameEpochRefreshUpdatesFieldsWithoutNewReport() {
        store.layout = E2;
        holder.refresh("t1");
        BusLayout cleared = new BusLayout(2, 4, null, null, 2L);
        store.layout = cleared;
        holder.refresh("t1");
        assertThat(holder.current()).contains(cleared);
        assertThat(store.marks).containsExactly("2:t1");
    }

    @Test
    void reporterNullNeverMarks() {
        store.layout = E1;
        holder.refresh(null);
        store.layout = E2;
        holder.refresh(null);
        holder.refresh(null);
        assertThat(holder.current()).contains(E2);
        assertThat(store.marks).isEmpty();
    }

    @Test
    void applySetsLayoutDirectly() {
        holder.apply(E2);
        assertThat(holder.current()).contains(E2);
        try (BusLayoutHolder.Lease lease = holder.begin()) {
            assertThat(lease.layout()).contains(E2);
        }
        assertThat(store.marks).isEmpty();
    }

    @Test
    void olderEpochIsIgnored() {
        store.layout = E2;
        holder.refresh("t1");
        store.layout = E1;
        holder.refresh("t1");
        assertThat(holder.current()).as("epoch 回退的布局被忽略").contains(E2);

        holder.apply(E1);
        assertThat(holder.current()).contains(E2);
        assertThat(store.marks).as("E2 仍有 prevEpoch，第二次刷新续报").containsExactly("2:t1", "2:t1");
    }

    @Test
    void sameEpochPrevClearedIsAccepted() {
        holder.apply(E2);
        BusLayout cleared = new BusLayout(2, 4, null, null, 2L);
        holder.apply(cleared);
        assertThat(holder.current()).contains(cleared);
    }

    @Test
    void defaultHolderIsReadyWithoutAnyRead() {
        assertThat(holder.ready()).isTrue();
        try (BusLayoutHolder.Lease lease = holder.begin()) {
            assertThat(lease.ready()).isTrue();
            assertThat(lease.layout()).isEmpty();
        }
    }

    @Test
    void strictHolderIsNotReadyUntilFirstSuccessfulRead() {
        holder.requireInitialRead();
        try (BusLayoutHolder.Lease lease = holder.begin()) {
            assertThat(lease.ready()).as("从未读到：不得按「尚无布局」写旧单流").isFalse();
        }
        assertThat(holder.ready()).isFalse();

        store.readFailure = new IllegalStateException("redis down");
        holder.refresh("t1");
        assertThat(holder.ready()).as("读失败不算读到").isFalse();

        store.readFailure = null;
        holder.refresh("t1");
        assertThat(holder.ready()).as("确认布局键不存在").isTrue();
        try (BusLayoutHolder.Lease lease = holder.begin()) {
            assertThat(lease.ready()).isTrue();
            assertThat(lease.layout()).isEmpty();
        }
        assertThat(store.marks).isEmpty();
    }

    @Test
    void strictHolderReadyAfterReadingLayoutOrApply() {
        holder.requireInitialRead();
        store.layout = E1;
        holder.refresh("t1");
        assertThat(holder.ready()).isTrue();

        BusLayoutHolder other = new BusLayoutHolder(store);
        other.requireInitialRead();
        other.apply(E2);
        assertThat(other.ready()).isTrue();
    }

    @Test
    void strictLeaseBeforeFirstReadDoesNotBlockReport() {
        holder.requireInitialRead();
        BusLayoutHolder.Lease neverRead = holder.begin();
        store.layout = E1;
        holder.refresh("t1");
        assertThat(store.marks).as("未就绪的调用不会写任何流，不挡报告").containsExactly("1:t1");
        neverRead.close();
    }

    @Test
    void reReportsWhileSwitchUnsealedOnly() {
        store.layout = E1;
        holder.refresh("t1");
        holder.refresh("t1");
        assertThat(store.marks).as("E1 没有 prevEpoch，报告一次即可").containsExactly("1:t1");

        store.layout = E2;
        holder.refresh("t1");
        holder.refresh("t1");
        holder.refresh("t1");
        assertThat(store.marks).containsExactly("1:t1", "2:t1", "2:t1", "2:t1");

        store.markFailure = new IllegalStateException("redis down");
        holder.refresh("t1");
        store.markFailure = null;
        store.layout = new BusLayout(2, 4, null, null, 2L);
        holder.refresh("t1");
        assertThat(store.marks).as("上一布局清除后不再续报").hasSize(4);
    }
}
