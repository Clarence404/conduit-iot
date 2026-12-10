package dev.conduit.server.bus;

import dev.conduit.server.bus.BusLayoutService.GroupInfo;
import dev.conduit.common.bus.BusLayout;
import dev.conduit.common.bus.BusLayoutHolder;
import dev.conduit.common.bus.BusLayoutStore;
import dev.conduit.common.bus.MessageBusProperties;
import dev.conduit.server.pipeline.PipelineProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 布局服务的纯函数部分：条目 id 比较与「旧流已全部确认」的判断（spec 3.3 删除旧流的前提）。 */
class BusLayoutServiceTest {

    @Test
    void comparesStreamIdsNumerically() {
        assertThat(BusLayoutService.compareIds("10-0", "9-5")).isPositive();
        assertThat(BusLayoutService.compareIds("5-10", "5-9")).isPositive();
        assertThat(BusLayoutService.compareIds("5-0", "5")).isZero();
        assertThat(BusLayoutService.compareIds("", "0-0")).isZero();
        assertThat(BusLayoutService.compareIds("1-0", "18446744073709551615-0")).isNegative();
    }

    @Test
    void drainedRequiresNoPendingAndNoUnread() {
        assertThat(new GroupInfo(false, false, 0, -1, "", "").drained()).as("流不存在").isTrue();
        assertThat(new GroupInfo(true, true, 0, 0, "5-0", "5-0").drained()).isTrue();
        assertThat(new GroupInfo(true, true, 1, 0, "5-0", "5-0").drained()).as("有待确认").isFalse();
        assertThat(new GroupInfo(true, true, 0, 2, "5-0", "7-0").drained()).as("有未读").isFalse();
        assertThat(new GroupInfo(true, true, 0, -1, "7-0", "7-0").drained()).as("lag 未知时比较位置").isTrue();
        assertThat(new GroupInfo(true, true, 0, -1, "5-0", "7-0").drained()).isFalse();
        assertThat(new GroupInfo(true, false, 0, -1, "", "7-0").drained()).as("有条目但没有入库组").isFalse();
        assertThat(new GroupInfo(true, false, 0, -1, "", "0-0").drained()).as("从未写入过的空流").isTrue();
    }

    @Test
    void propertiesRejectNonPositiveIntervals() {
        assertThatThrownBy(() -> new BusLayoutProperties(true, Duration.ZERO, Duration.ofSeconds(10)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("interval");
        assertThatThrownBy(() -> new BusLayoutProperties(true, Duration.ofSeconds(2), Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lag-interval");
    }

    // ---- 封口状态的缓存只属于它所属的 epoch（终审修复 1）----

    private static final long NOW = 1_800_000_000_000L;

    /** 用 mock 的 store 构造服务：封口等待 30 秒、保留期 24 小时（本组用例不会走到删除）。 */
    private static BusLayoutService service(BusLayoutStore store) {
        MessageBusProperties busProps = new MessageBusProperties("conduit:stream:up", "test:dead", 1000, 1000, 0,
                Duration.ofSeconds(1), 4, Duration.ofSeconds(30), Duration.ofHours(24));
        PipelineProperties pipeline = new PipelineProperties(true, "conduit-server", "c", 100, Duration.ofMillis(10),
                Duration.ofSeconds(60), Duration.ofSeconds(10), 5, 1);
        return new BusLayoutService(store, new BusLayoutHolder(store), mock(StringRedisTemplate.class),
                mock(JdbcTemplate.class), busProps, new BusLayoutProperties(true, Duration.ofSeconds(2),
                Duration.ofSeconds(10)), pipeline, new SimpleMeterRegistry(), Duration.ofSeconds(15));
    }

    /** 上一 epoch 0 已封口的服务：布局 epoch 1、prevEpoch 0。 */
    private static BusLayoutStore sealedEpochZeroStore() {
        BusLayoutStore store = mock(BusLayoutStore.class);
        when(store.read()).thenReturn(Optional.of(new BusLayout(1, 4, 0L, 1, NOW - 120_000)));
        when(store.sealedAt(0)).thenReturn(Optional.of(NOW - 60_000));
        when(store.sealedAt(1)).thenReturn(Optional.empty());
        when(store.redisTimeMillis()).thenReturn(NOW);
        return store;
    }

    @Test
    void switchRightAfterOldPrevWasSealedIsNotReportedSealed() {
        BusLayoutStore store = sealedEpochZeroStore();
        BusLayoutService s = service(store);
        s.runOnce();
        assertThat(s.isSealed(0)).isTrue();

        // 另一个实例已删旧流、清了 prevEpoch，本实例尚未刷新就被调用切换：缓存里还是 epoch 0 的封口时刻
        when(store.switchTo(8)).thenReturn(new BusLayout(2, 8, 1L, 4, NOW));
        s.switchTo(8);

        assertThat(s.isSealed(1)).as("新的上一 epoch 刚切换，不能借用 epoch 0 的封口").isFalse();
        assertThat(s.state().sealedAt()).isNull();
        assertThat(s.isSealed(0)).as("更早的 epoch 早已完成").isTrue();
    }

    @Test
    void staleCachedSealForAnotherEpochNeverAnswersTrue() {
        BusLayoutStore store = sealedEpochZeroStore();
        BusLayoutService s = service(store);
        s.runOnce();
        assertThat(s.state().sealedAt()).isEqualTo(NOW - 60_000);

        // 下一轮读到别的实例切换后的布局（grace 未过，不封口）
        when(store.read()).thenReturn(Optional.of(new BusLayout(2, 8, 1L, 4, NOW - 1_000)));
        s.runOnce();

        assertThat(s.isSealed(1)).isFalse();
        assertThat(s.state().sealedAt()).isNull();
        assertThat(s.state().prevDeleteAfter()).isNull();
    }
}
