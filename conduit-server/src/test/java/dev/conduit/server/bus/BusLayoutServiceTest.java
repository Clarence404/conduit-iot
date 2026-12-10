package dev.conduit.server.bus;

import dev.conduit.server.bus.BusLayoutService.GroupInfo;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
}
