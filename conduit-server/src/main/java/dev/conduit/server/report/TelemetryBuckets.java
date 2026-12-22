package dev.conduit.server.report;

import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryQueryBuilder.AggColumn;
import dev.conduit.server.telemetry.InfluxTime;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * 遥测报表的桶计算（V0.6-C spec 3.3）。纯函数。
 * 报表以周期起点（计划时区的本地 0 点）为 date_bin 原点查小时桶（{@link HistoryQueryBuilder#aggregateFrom}）；
 * 日报直接用小时桶，周报与月报在这里把小时桶归并到本地日。本地日按 {@link LocalDate#atStartOfDay(ZoneId)} 划分，
 * 因此夏令时切换日为 23 / 25 小时、半小时时区的日界落在 UTC 半点，都能正确对齐。
 * 缺测语义：无样本的桶 / 日不出现在结果中，测点无样本时值为 null，从不补 0。
 */
public final class TelemetryBuckets {

    private static final Duration HOUR = Duration.ofHours(1);

    private TelemetryBuckets() {
    }

    /**
     * 逐小时的桶起点，左闭右开 [start, end)。
     *
     * @param start 第一个桶起点（通常为周期起点）
     * @param end   周期终点（不含）
     * @return 起点列表；end 不晚于 start 时为空
     */
    public static List<Instant> hourStarts(Instant start, Instant end) {
        List<Instant> hours = new ArrayList<>();
        for (Instant t = start; t.isBefore(end); t = t.plus(HOUR)) {
            hours.add(t);
        }
        return hours;
    }

    /**
     * 周期内每个本地日的起点（{@code LocalDate.atStartOfDay(zone)}），从 start 所在的本地日起，到起点不早于 end 为止。
     * start 应为本地 0 点（报表周期起点总是如此），否则第一个元素早于 start。
     *
     * @param start 周期起点
     * @param end   周期终点（不含）
     * @param zone  计划时区
     * @return 升序的本地日起点
     */
    public static List<Instant> localDayStarts(Instant start, Instant end, ZoneId zone) {
        List<Instant> days = new ArrayList<>();
        for (LocalDate d = LocalDate.ofInstant(start, zone); ; d = d.plusDays(1)) {
            Instant dayStart = d.atStartOfDay(zone).toInstant();
            if (!dayStart.isBefore(end)) {
                return days;
            }
            days.add(dayStart);
        }
    }

    /**
     * 按桶起点列 t 索引查询结果（经 {@link InfluxTime#epochMillis}）。没有返回的桶不在 map 中（调用方输出空单元格，不补 0）。
     *
     * @param rows {@link HistoryQueryBuilder#aggregateFrom} 的结果行
     * @return 桶起点 → 行，保持输入顺序
     */
    public static Map<Instant, Map<String, Object>> byStart(List<Map<String, Object>> rows) {
        Map<Instant, Map<String, Object>> byStart = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            byStart.put(Instant.ofEpochMilli(InfluxTime.epochMillis(row.get("t"))), row);
        }
        return byStart;
    }

    /**
     * 把小时桶归并到本地日。输出行与小时行使用相同的别名（avg_i、min_i、max_i、last_i，另有当日总条数 n_i），
     * 可直接交给导出的单元格写出：
     * <ul>
     *   <li>平均 = Σ(avg × n) ÷ Σn（精确加权平均）；最小 / 最大取各小时的极值，保留原值类型（INT 仍为整数）。</li>
     *   <li>状态列（布尔、枚举）取当天最后一个有值的小时桶的值。</li>
     *   <li>每个小时桶归入起点不晚于它的最近一个本地日；早于第一个日起点、或不早于周期终点 {@code end} 的桶忽略
     *   （查询按 [from, to) 取数，正常不会返回后者；这里再挡一次，避免并进最后一天）。</li>
     *   <li>当天全部测点都没有样本的日不出现在结果中；某测点当天无样本时其列为 null。</li>
     * </ul>
     *
     * @param hourlyRows 小时桶结果行（含 t、各测点别名，数值列须带 n_i）
     * @param columns    与查询一致的列定义（下标即别名序号）
     * @param dayStarts  本地日起点（{@link #localDayStarts}）
     * @param end        周期终点（不含）
     * @return 本地日起点 → 归并后的行，按日升序
     */
    public static Map<Instant, Map<String, Object>> mergeToDays(List<Map<String, Object>> hourlyRows,
                                                                 List<AggColumn> columns, List<Instant> dayStarts,
                                                                 Instant end) {
        NavigableMap<Instant, List<Map<String, Object>>> byDay = new TreeMap<>();
        for (Instant day : dayStarts) {
            byDay.put(day, new ArrayList<>());
        }
        List<Map<String, Object>> sorted = new ArrayList<>(hourlyRows);
        sorted.sort(Comparator.comparingLong(row -> InfluxTime.epochMillis(row.get("t"))));
        for (Map<String, Object> row : sorted) {
            Instant t = Instant.ofEpochMilli(InfluxTime.epochMillis(row.get("t")));
            if (!t.isBefore(end)) {
                continue;
            }
            Map.Entry<Instant, List<Map<String, Object>>> day = byDay.floorEntry(t);
            if (day != null) {
                day.getValue().add(row);
            }
        }
        Map<Instant, Map<String, Object>> merged = new LinkedHashMap<>();
        byDay.forEach((day, hours) -> {
            Map<String, Object> row = mergeDay(hours, columns);
            if (row != null) {
                merged.put(day, row);
            }
        });
        return merged;
    }

    /** 归并一天的小时桶（已按时间升序）；全部测点无样本时返回 null。 */
    private static Map<String, Object> mergeDay(List<Map<String, Object>> hours, List<AggColumn> columns) {
        Map<String, Object> out = new HashMap<>();
        boolean any = false;
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).state()) {
                Object last = null;
                for (Map<String, Object> hour : hours) {
                    Object v = hour.get(HistoryQueryBuilder.lastAlias(i));
                    if (v != null) {
                        last = v;
                    }
                }
                out.put(HistoryQueryBuilder.lastAlias(i), last);
                any |= last != null;
                continue;
            }
            long n = 0;
            double sum = 0;
            Object min = null;
            Object max = null;
            for (Map<String, Object> hour : hours) {
                long count = hour.get(HistoryQueryBuilder.countAlias(i)) instanceof Number c ? c.longValue() : 0;
                Object avg = hour.get(HistoryQueryBuilder.avgAlias(i));
                if (count <= 0 || !(avg instanceof Number a)) {
                    continue;
                }
                n += count;
                sum += a.doubleValue() * count;
                min = extreme(min, hour.get(HistoryQueryBuilder.minAlias(i)), true);
                max = extreme(max, hour.get(HistoryQueryBuilder.maxAlias(i)), false);
            }
            out.put(HistoryQueryBuilder.avgAlias(i), n > 0 ? sum / n : null);
            out.put(HistoryQueryBuilder.minAlias(i), n > 0 ? min : null);
            out.put(HistoryQueryBuilder.maxAlias(i), n > 0 ? max : null);
            out.put(HistoryQueryBuilder.countAlias(i), n);
            any |= n > 0;
        }
        return any ? out : null;
    }

    /** 取较小（min = true）或较大的值，保留原对象；null 视为不存在。整数之间按 long 比较，避免大整数精度损失。 */
    private static Object extreme(Object current, Object candidate, boolean min) {
        if (!(candidate instanceof Number c)) {
            return current;
        }
        if (!(current instanceof Number cur)) {
            return candidate;
        }
        int cmp = isIntegral(cur) && isIntegral(c)
                ? Long.compare(c.longValue(), cur.longValue())
                : Double.compare(c.doubleValue(), cur.doubleValue());
        return (min ? cmp < 0 : cmp > 0) ? candidate : current;
    }

    private static boolean isIntegral(Number n) {
        return n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte;
    }
}
