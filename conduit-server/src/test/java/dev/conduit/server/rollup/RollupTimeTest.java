package dev.conduit.server.rollup;

import dev.conduit.server.rollup.HourlyHistory.Segment;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 时刻换算、片段划分与单元合并的单元测试。 */
class RollupTimeTest {

    static long at(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    /** 一天按 UTC+8 切分，24 小时存在当天开头的 24 秒里，都落在时序库同一个 10 分钟文件。 */
    @Test
    void hoursOfADayAreStoredInItsFirstSeconds() {
        long day = RollupTime.dayOf(at("2026-12-27T16:00:00Z"));
        assertThat(RollupTime.dayStart(day)).isEqualTo(at("2026-12-27T16:00:00Z"));
        assertThat(RollupTime.dayOf(at("2026-12-27T15:59:59.999Z"))).isEqualTo(day - 1);
        assertThat(RollupTime.stored(at("2026-12-28T15:00:00Z"))).isEqualTo(at("2026-12-27T16:00:23Z"));
        for (long h = RollupTime.dayStart(day); h < RollupTime.dayStart(day + 1); h += RollupTime.HOUR) {
            assertThat(RollupTime.hourOf(RollupTime.stored(h))).isEqualTo(h);
        }
    }

    /** 两头不满一小时的、不可用的日子现查；相邻的连成一段。 */
    @Test
    void segmentsCoverWhatTheRollupCannot() {
        long from = at("2026-12-25T16:20:00Z");
        long to = at("2026-12-28T17:30:00Z");
        long d26 = RollupTime.dayOf(at("2026-12-26T00:00:00Z"));

        assertThat(HourlyHistory.segments(from, to, Set.of(d26, d26 + 1, d26 + 2))).containsExactly(
                new Segment(from, at("2026-12-25T17:00:00Z")), new Segment(at("2026-12-28T16:00:00Z"), to));
        assertThat(HourlyHistory.segments(from, to, Set.of(d26, d26 + 2))).containsExactly(
                new Segment(from, at("2026-12-25T17:00:00Z")),
                new Segment(at("2026-12-26T16:00:00Z"), at("2026-12-27T16:00:00Z")),
                new Segment(at("2026-12-28T16:00:00Z"), to));
        assertThat(HourlyHistory.segments(from, to, Set.of())).containsExactly(new Segment(from, to));
        assertThat(HourlyHistory.segments(from, from + 60_000, Set.of(d26))).containsExactly(new Segment(from, from + 60_000));
    }

    @Test
    void mergedCellsKeepTotalsAndTheLatestValue() {
        HourCell a = new HourCell(3, 6.0, 1L, 9_007_199_254_740_993L, 5L, 100);
        HourCell b = new HourCell(1, 4.0, 4L, 4L, 4L, 50);
        assertThat(a.plus(b)).isEqualTo(new HourCell(4, 10.0, 1L, 9_007_199_254_740_993L, 5L, 100));
        assertThat(b.plus(a)).isEqualTo(a.plus(b));
        assertThat(new HourCell(1, null, null, null, true, 1).plus(new HourCell(1, null, null, null, false, 2)))
                .isEqualTo(new HourCell(2, null, null, null, false, 2));
    }
}
