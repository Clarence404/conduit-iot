package dev.conduit.server.rollup;

import dev.conduit.server.rollup.RollupSql.Column;
import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryQueryBuilder.AggColumn;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.InfluxSchema;
import dev.conduit.server.telemetry.InfluxSchema.ColumnType;
import dev.conduit.server.telemetry.InfluxTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * 一台设备按小时的历史：已算好的小时读汇总，其余（今天、还没算的、有补传没重算的、范围两头不满一小时的）
 * 现查原始数据，拼成一份。两边用同一段聚合表达式，结果与全部现查一致。
 *
 * <p>时序库的异常原样抛出，由调用方映射；读不到补传登记（Redis 不可用）时全部现查，宁可慢也不显示旧数。
 */
@Component
public class HourlyHistory {

    private static final Logger log = LoggerFactory.getLogger(HourlyHistory.class);
    /** 现查的片段超过这个数时，整段一次现查：每个片段都是一次请求。 */
    static final int MAX_SEGMENTS = 6;

    /** 一段要现查的范围 [from, to)。 */
    record Segment(long from, long to) {
    }

    /**
     * 查询结果。
     *
     * @param hours   小时开始 → 各测点的汇总（按请求顺序，没有数据为 null），没有任何数据的小时不出现
     * @param columns 请求的测点
     */
    public record Hourly(TreeMap<Long, HourCell[]> hours, List<AggColumn> columns) {

        /** 条数最多的测点有多少条。 */
        public long maxCount() {
            long max = 0;
            for (int i = 0; i < columns.size(); i++) {
                long n = 0;
                for (HourCell[] cells : hours.values()) {
                    n += cells[i] == null ? 0 : cells[i].n();
                }
                max = Math.max(max, n);
            }
            return max;
        }

        /** 每个测点每小时最多一条：此时汇总里就有每条的原值与时刻，不用再查原始数据。 */
        public boolean oneEachHour() {
            return hours.values().stream().allMatch(cells -> {
                for (HourCell c : cells) {
                    if (c != null && c.n() > 1) {
                        return false;
                    }
                }
                return true;
            });
        }

        /**
         * 合并成更大的桶（桶宽须为整小时，原点 1970-01-01 UTC），行的形状与
         * {@link HistoryQueryBuilder#aggregate} 的结果相同，按时间升序。
         */
        public List<Map<String, Object>> rows(long bucketSeconds) {
            long width = bucketSeconds * 1000;
            TreeMap<Long, HourCell[]> merged = new TreeMap<>();
            hours.forEach((hour, cells) -> merged.merge(Math.floorDiv(hour, width) * width, cells, HourlyHistory::merge));
            List<Map<String, Object>> rows = new ArrayList<>(merged.size());
            merged.forEach((t, cells) -> {
                Map<String, Object> row = new HashMap<>();
                row.put("t", InfluxTime.iso(t));
                for (int i = 0; i < cells.length; i++) {
                    HourCell c = cells[i];
                    row.put(HistoryQueryBuilder.countAlias(i), c == null ? 0L : c.n());
                    if (c == null) {
                        continue;
                    }
                    if (columns.get(i).state()) {
                        row.put(HistoryQueryBuilder.lastAlias(i), c.last());
                    } else {
                        row.put(HistoryQueryBuilder.avgAlias(i), c.sum() / c.n());
                        row.put(HistoryQueryBuilder.minAlias(i), c.min());
                        row.put(HistoryQueryBuilder.maxAlias(i), c.max());
                    }
                }
                rows.add(row);
            });
            return rows;
        }
    }

    private final RollupStore store;
    private final LateData late;
    private final InfluxSchema schema;
    private final RollupProperties props;

    HourlyHistory(RollupStore store, LateData late, InfluxSchema schema, RollupProperties props) {
        this.store = store;
        this.late = late;
        this.schema = schema;
        this.props = props;
    }

    /**
     * 查一台设备在范围内每小时的汇总。
     *
     * @param columns 已确认存在的测点，至少一个
     * @return 汇总已关闭，或测点类型不支持时为空，由调用方直接查原始数据
     */
    public Optional<Hourly> query(Scope scope, List<AggColumn> columns) {
        if (!props.enabled()) {
            return Optional.empty();
        }
        Map<String, ColumnType> types = schema.lookup(columns.stream().map(AggColumn::identifier).toList());
        List<Column> cols = new ArrayList<>();
        for (AggColumn c : columns) {
            ColumnType type = types.get(c.identifier());
            boolean numeric = type == ColumnType.FLOAT || type == ColumnType.INTEGER;
            if (!numeric && !(type == ColumnType.BOOLEAN && c.state())) {
                return Optional.empty();
            }
            cols.add(new Column(c.identifier(), type));
        }
        Set<Long> days = usableDays(scope);
        List<Segment> live = segments(scope.from(), scope.to(), days);
        if (live.size() > MAX_SEGMENTS) {
            days = Set.of();
            live = List.of(new Segment(scope.from(), scope.to()));
        }
        TreeMap<Long, HourCell[]> hours = new TreeMap<>();
        if (!days.isEmpty()) {
            long from = RollupTime.hourCeil(scope.from());
            long to = RollupTime.hourFloor(scope.to());
            Set<Long> use = days;
            store.read(scope, cols, days.stream().min(Long::compare).get(), days.stream().max(Long::compare).get())
                    .forEach((hour, cells) -> {
                        if (hour >= from && hour < to && use.contains(RollupTime.dayOf(hour))) {
                            hours.put(hour, cells);
                        }
                    });
        }
        for (Segment s : live) {
            for (Map<String, Object> row : store.query(RollupSql.live(
                    new Scope(scope.tenantId(), scope.productKey(), scope.deviceKey(), s.from(), s.to()), cols))) {
                HourCell[] cells = new HourCell[cols.size()];
                boolean any = false;
                for (int i = 0; i < cells.length; i++) {
                    cells[i] = RollupSql.cell(row, i, cols.get(i).type());
                    any |= cells[i] != null;
                }
                if (any) {
                    hours.merge(InfluxTime.epochMillis(row.get("t")), cells, HourlyHistory::merge);
                }
            }
        }
        log.debug("Hourly history: deviceKey={} rollupDays={} liveSegments={} hours={}", scope.deviceKey(), days.size(),
                live.size(), hours.size());
        return Optional.of(new Hourly(hours, columns));
    }

    /** 范围涉及的日子里，汇总可以直接使用的。 */
    private Set<Long> usableDays(Scope scope) {
        long first = Math.max(RollupTime.dayOf(scope.from()), store.oldestDay());
        long last = RollupTime.dayOf(scope.to() - 1);
        Map<Long, Long> done = store.doneDays();
        List<Long> days = new ArrayList<>();
        for (long d = first; d <= last; d++) {
            if (done.containsKey(d)) {
                days.add(d);
            }
        }
        if (days.isEmpty()) {
            return Set.of();
        }
        try {
            Set<Long> usable = new HashSet<>(days);
            usable.removeAll(late.pending(scope.deviceKey(), days));
            return usable;
        } catch (DataAccessException e) {
            log.warn("Cannot read late data marks, querying raw data instead: {}", e.getMessage());
            return Set.of();
        }
    }

    /** 除去可用日子里完整落在范围内的小时，其余连成的片段。 */
    static List<Segment> segments(long from, long to, Set<Long> days) {
        List<Segment> result = new ArrayList<>();
        long start = -1;
        for (long hour = RollupTime.hourFloor(from); hour < to; hour += RollupTime.HOUR) {
            boolean covered = hour >= from && hour + RollupTime.HOUR <= to && days.contains(RollupTime.dayOf(hour));
            long at = Math.max(hour, from);
            if (!covered && start < 0) {
                start = at;
            } else if (covered && start >= 0) {
                result.add(new Segment(start, at));
                start = -1;
            }
        }
        if (start >= 0) {
            result.add(new Segment(start, to));
        }
        return result;
    }

    private static HourCell[] merge(HourCell[] a, HourCell[] b) {
        HourCell[] r = new HourCell[a.length];
        for (int i = 0; i < r.length; i++) {
            r[i] = a[i] == null ? b[i] : b[i] == null ? a[i] : a[i].plus(b[i]);
        }
        return r;
    }
}
