package dev.conduit.server.report;

import dev.conduit.server.telemetry.HistoryQueryBuilder.AggColumn;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** TelemetryBuckets 的单元测试：本地日边界（夏令时、半小时时区）、小时桶按本地日加权归并、缺测不补零。 */
class TelemetryBucketsTest {

    static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");
    static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    static final List<AggColumn> COLUMNS = List.of(new AggColumn("pac", false), new AggColumn("on", true));

    /** 夏令时开始日 23 个小时桶，结束日 25 个。 */
    @Test
    void berlinDstDayHourCounts() {
        assertThat(hoursOf(LocalDate.of(2026, 3, 29), BERLIN)).hasSize(23);
        assertThat(hoursOf(LocalDate.of(2026, 10, 25), BERLIN)).hasSize(25);
        assertThat(hoursOf(LocalDate.of(2026, 12, 15), BERLIN)).hasSize(24);
    }

    @Test
    void kolkataDayStart() {
        Instant start = LocalDate.of(2026, 12, 15).atStartOfDay(KOLKATA).toInstant();
        Instant end = LocalDate.of(2026, 12, 17).atStartOfDay(KOLKATA).toInstant();

        assertThat(start).isEqualTo(Instant.parse("2026-12-14T18:30:00Z"));
        assertThat(TelemetryBuckets.localDayStarts(start, end, KOLKATA)).containsExactly(
                Instant.parse("2026-12-14T18:30:00Z"), Instant.parse("2026-12-15T18:30:00Z"));
        assertThat(TelemetryBuckets.hourStarts(start, end)).hasSize(48)
                .first().isEqualTo(Instant.parse("2026-12-14T18:30:00Z"));
    }

    @Test
    void berlinWeekDayStartsAcrossDst() {
        Instant start = LocalDate.of(2026, 3, 23).atStartOfDay(BERLIN).toInstant();
        Instant end = LocalDate.of(2026, 3, 30).atStartOfDay(BERLIN).toInstant();

        List<Instant> days = TelemetryBuckets.localDayStarts(start, end, BERLIN);

        assertThat(days).hasSize(7);
        assertThat(days.get(6)).isEqualTo(Instant.parse("2026-03-28T23:00:00Z"));
        assertThat(TelemetryBuckets.hourStarts(start, end)).hasSize(7 * 24 - 1);
    }

    /** 平均 = Σ(avg × n) ÷ Σn；最小 / 最大取两桶极值，保留原值类型。 */
    @Test
    void weightedAverage() {
        Instant day = LocalDate.of(2026, 12, 15).atStartOfDay(SHANGHAI).toInstant();
        List<Map<String, Object>> hours = List.of(
                hour(day.plusSeconds(3600), 10.0, 5.0, 15.0, 1L, null),
                hour(day.plusSeconds(7200), 20.0, 2.0, 30.0, 3L, null));

        Map<Instant, Map<String, Object>> merged = TelemetryBuckets.mergeToDays(hours, COLUMNS, List.of(day),
                day.plusSeconds(86400));

        assertThat(merged).containsOnlyKeys(day);
        Map<String, Object> row = merged.get(day);
        assertThat(row.get("avg_0")).isEqualTo(17.5);
        assertThat(row.get("min_0")).isEqualTo(2.0);
        assertThat(row.get("max_0")).isEqualTo(30.0);
        assertThat(row.get("n_0")).isEqualTo(4L);
        assertThat(row.get("last_1")).isNull();
    }

    /** INT 测点的极值保持 Long，不变成浮点。 */
    @Test
    void integerExtremesKeepType() {
        Instant day = LocalDate.of(2026, 12, 15).atStartOfDay(SHANGHAI).toInstant();
        List<Map<String, Object>> hours = List.of(
                hour(day, 3.0, 3L, 3L, 1L, null),
                hour(day.plusSeconds(3600), 7.0, 7L, 7L, 1L, null));

        Map<String, Object> row = TelemetryBuckets.mergeToDays(hours, COLUMNS, List.of(day),
                day.plusSeconds(86400)).get(day);

        assertThat(row.get("min_0")).isEqualTo(3L);
        assertThat(row.get("max_0")).isEqualTo(7L);
        assertThat(row.get("avg_0")).isEqualTo(5.0);
    }

    /** 状态列取当天最后一个有值的小时桶：10 点 true、11 点 null、12 点 false → false；输入顺序无关。 */
    @Test
    void stateTakesLastNonNullHour() {
        Instant day = LocalDate.of(2026, 12, 15).atStartOfDay(SHANGHAI).toInstant();
        List<Map<String, Object>> hours = List.of(
                hour(day.plusSeconds(12 * 3600), null, null, null, 0L, false),
                hour(day.plusSeconds(10 * 3600), null, null, null, 0L, true),
                hour(day.plusSeconds(11 * 3600), 1.0, 1.0, 1.0, 1L, null));

        Map<String, Object> row = TelemetryBuckets.mergeToDays(hours, COLUMNS, List.of(day),
                day.plusSeconds(86400)).get(day);

        assertThat(row.get("last_1")).isEqualTo(false);
        assertThat(row.get("avg_0")).isEqualTo(1.0);
    }

    /** 当天全部测点无样本的日不出现；只有某个测点有样本的日出现，其他测点为 null。 */
    @Test
    void emptyDayAbsent() {
        Instant d1 = LocalDate.of(2026, 12, 15).atStartOfDay(SHANGHAI).toInstant();
        Instant d2 = LocalDate.of(2026, 12, 16).atStartOfDay(SHANGHAI).toInstant();
        Instant d3 = LocalDate.of(2026, 12, 17).atStartOfDay(SHANGHAI).toInstant();
        List<Map<String, Object>> hours = List.of(
                hour(d1.plusSeconds(3600), null, null, null, 0L, true),
                hour(d2.plusSeconds(3600), null, null, null, 0L, null));

        Map<Instant, Map<String, Object>> merged = TelemetryBuckets.mergeToDays(hours, COLUMNS, List.of(d1, d2, d3),
                d3.plusSeconds(86400));

        assertThat(merged).containsOnlyKeys(d1);
        assertThat(merged.get(d1).get("avg_0")).isNull();
        assertThat(merged.get(d1).get("min_0")).isNull();
        assertThat(merged.get(d1).get("max_0")).isNull();
        assertThat(merged.get(d1).get("last_1")).isEqualTo(true);
    }

    /** 小时桶归到所属本地日（Kolkata 日界在 UTC 18:30）；早于第一个日起点的桶忽略。 */
    @Test
    void hoursGoToTheirLocalDay() {
        Instant d1 = Instant.parse("2026-12-14T18:30:00Z");
        Instant d2 = Instant.parse("2026-12-15T18:30:00Z");
        List<Map<String, Object>> hours = List.of(
                hour(Instant.parse("2026-12-14T17:30:00Z"), 99.0, 99.0, 99.0, 1L, null),
                hour(Instant.parse("2026-12-15T17:30:00Z"), 1.0, 1.0, 1.0, 1L, null),
                hour(Instant.parse("2026-12-15T18:30:00Z"), 2.0, 2.0, 2.0, 1L, null));

        Map<Instant, Map<String, Object>> merged = TelemetryBuckets.mergeToDays(hours, COLUMNS, List.of(d1, d2),
                d2.plusSeconds(86400));

        assertThat(merged.get(d1).get("avg_0")).isEqualTo(1.0);
        assertThat(merged.get(d2).get("avg_0")).isEqualTo(2.0);
    }

    /** 月报 2028-02（闰年）：周期 29 个本地日。 */
    @Test
    void february2028Has29Days() {
        ReportCalendar.Rule rule = new ReportCalendar.Rule(ReportFrequency.MONTHLY, null, LocalTime.of(8, 0), SHANGHAI);
        Instant trigger = LocalDate.of(2028, 3, 1).atTime(8, 0).atZone(SHANGHAI).toInstant();
        ReportCalendar.Period period = ReportCalendar.periodFor(rule, trigger);

        assertThat(period.label()).isEqualTo("2028-02");
        assertThat(TelemetryBuckets.localDayStarts(period.start(), period.end(), SHANGHAI)).hasSize(29);
    }

    /** 周期终点及之后的小时桶不归入任何日（不会被并进最后一天）。 */
    @Test
    void hoursAtOrAfterEndDropped() {
        Instant day = LocalDate.of(2026, 12, 15).atStartOfDay(SHANGHAI).toInstant();
        Instant end = day.plusSeconds(86400);
        List<Map<String, Object>> hours = List.of(
                hour(day.plusSeconds(3600), 1.0, 1.0, 1.0, 1L, null),
                hour(end, 100.0, 100.0, 100.0, 1L, true),
                hour(end.plusSeconds(3600), 200.0, 200.0, 200.0, 1L, false));

        Map<Instant, Map<String, Object>> merged = TelemetryBuckets.mergeToDays(hours, COLUMNS, List.of(day), end);

        assertThat(merged).containsOnlyKeys(day);
        assertThat(merged.get(day).get("avg_0")).isEqualTo(1.0);
        assertThat(merged.get(day).get("max_0")).isEqualTo(1.0);
        assertThat(merged.get(day).get("n_0")).isEqualTo(1L);
        assertThat(merged.get(day).get("last_1")).isNull();
    }

    /** byStart 按 t 索引；缺失的小时不在 map 中，不补 0。 */
    @Test
    void hourlyGapNotZero() {
        Instant start = Instant.parse("2026-12-14T16:00:00Z");
        Map<String, Object> a = new HashMap<>(Map.of("t", "2026-12-14T16:00:00", "avg_0", 1.0));
        Map<String, Object> c = new HashMap<>(Map.of("t", "2026-12-14T18:00:00", "avg_0", 0.0));

        Map<Instant, Map<String, Object>> byStart = TelemetryBuckets.byStart(List.of(a, c));

        assertThat(byStart).containsOnlyKeys(start, start.plusSeconds(7200));
        assertThat(byStart.get(start.plusSeconds(3600))).isNull();
        assertThat(byStart.get(start.plusSeconds(7200)).get("avg_0")).isEqualTo(0.0);
    }

    private static List<Instant> hoursOf(LocalDate date, ZoneId zone) {
        return TelemetryBuckets.hourStarts(date.atStartOfDay(zone).toInstant(),
                date.plusDays(1).atStartOfDay(zone).toInstant());
    }

    /** 一个小时桶行：t 为不带时区的 UTC 字符串（同 InfluxDB 返回）。 */
    private static Map<String, Object> hour(Instant t, Object avg, Object min, Object max, Long n, Object last) {
        Map<String, Object> row = new HashMap<>();
        row.put("t", t.toString().replace("Z", ""));
        row.put("avg_0", avg);
        row.put("min_0", min);
        row.put("max_0", max);
        row.put("n_0", n);
        row.put("last_1", last);
        return row;
    }
}
