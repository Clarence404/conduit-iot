package dev.conduit.server.rules.runtime;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 流位置信息的判断：截断（最大已删除 id 越过读取位置）、按时间的积压与保留窗口、条目 id 比较。 */
class StreamReaderInfoTest {

    @Test
    void truncationIsDetectedWhenUnreadEntriesWereTrimmedOrDeleted() {
        // 当前最早条目 300-0：位置早于它即截断，位置在其后不算
        StreamReader.Info trimmed = new StreamReader.Info(true, "300-0", "500-0", "0-0", 1000, 10, 4);
        assertThat(trimmed.truncatedAfter("299-5")).isTrue();
        assertThat(trimmed.truncatedAfter("300-0")).isFalse();
        assertThat(trimmed.truncatedAfter("400-0")).isFalse();
        // 从未读过：有过条目被删就算截断
        assertThat(trimmed.truncatedAfter("0-0")).isTrue();
        assertThat(new StreamReader.Info(true, "1-0", "5-0", "0-0", 9, 3, 3).truncatedAfter("0-0")).isFalse();
        // XDEL 删过位置之后的条目
        assertThat(new StreamReader.Info(true, "1-0", "9-0", "7-0", 9, 5, 4).truncatedAfter("5-0")).isTrue();
        // 被裁空：流尾在位置之后
        assertThat(new StreamReader.Info(true, null, "9-0", "0-0", 9, 5, 0).truncatedAfter("5-0")).isTrue();
        assertThat(new StreamReader.Info(true, null, "9-0", "0-0", 9, 5, 0).truncatedAfter("9-0")).isFalse();
        assertThat(new StreamReader.Info(false, null, "0-0", "0-0", 9, 0, 0).truncatedAfter("0-0")).isFalse();
    }

    @Test
    void lagAndWindowAreMeasuredInStreamTime() {
        StreamReader.Info info = new StreamReader.Info(true, "1000-0", "4000-3", "0-0", 10_000, 9, 9);
        assertThat(info.lagMs("2500-7")).isEqualTo(1500);
        assertThat(info.lagMs("4000-3")).isZero();
        assertThat(info.lagMs("4000-2")).isZero();
        assertThat(info.windowMs()).isEqualTo(9000);
        assertThat(new StreamReader.Info(true, null, "0-0", "0-0", 10_000, 0, 0).windowMs()).isZero();
    }

    @Test
    void idsCompareNumerically() {
        assertThat(StreamIds.compare("10-0", "9-9")).isPositive();
        assertThat(StreamIds.compare("10-2", "10-10")).isNegative();
        assertThat(StreamIds.compare(null, "0-0")).isZero();
        assertThat(StreamIds.compare("0-0", "0-0")).isZero();
        assertThat(StreamIds.min("7-1", "7-0")).isEqualTo("7-0");
        assertThat(StreamIds.millis("1765432100000-12")).isEqualTo(1765432100000L);
    }
}
