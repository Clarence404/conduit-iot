package dev.conduit.server.rollup;

import dev.conduit.server.rollup.RollupSql.Column;
import dev.conduit.server.telemetry.HistoryQueryBuilder.SqlQuery;
import dev.conduit.server.telemetry.InfluxHttpException;
import dev.conduit.server.telemetry.InfluxSchema;
import dev.conduit.server.telemetry.InfluxSchema.ColumnType;
import dev.conduit.server.telemetry.InfluxTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.UncheckedIOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;

/**
 * 计算小时汇总：整天（全部设备）与补传（指定设备的一天）。写入按同一时刻覆盖，中途停下后重做不会重复。
 */
@Component
class RollupWorker {

    private static final Logger log = LoggerFactory.getLogger(RollupWorker.class);

    /** 一个时序文件覆盖的时间。 */
    private static final long FILE_SPAN = 600_000;

    private final RollupStore store;
    private final LateData late;
    private final InfluxSchema schema;
    private final RollupProperties props;
    private final Clock clock;

    RollupWorker(RollupStore store, LateData late, InfluxSchema schema, RollupProperties props, Clock clock) {
        this.store = store;
        this.late = late;
        this.schema = schema;
        this.props = props;
        this.clock = clock;
    }

    /**
     * 计算一整天并标记算好。
     *
     * @param proceed 每次查询前调用，返回 false 表示应当停下（实例在停止，或计算权已被别的实例拿走）
     * @return 是否算完
     */
    boolean day(long day, BooleanSupplier proceed) {
        long started = clock.millis();
        long from = RollupTime.dayStart(day);
        late.clear(day);
        store.writeSchemaRow(day);
        List<List<Column>> chunks = columns();
        List<String> bounds = bounds(from, proceed);
        if (bounds == null) {
            return false;
        }
        List<String> out = new ArrayList<>();
        long rows = 0;
        if (!bounds.isEmpty()) {
            for (long hour = from; hour < from + RollupTime.DAY; hour += RollupTime.HOUR) {
                long to = hour + RollupTime.HOUR;
                for (int b = 0; b < bounds.size(); b++) {
                    String first = b == 0 ? null : bounds.get(b);
                    String before = b + 1 == bounds.size() ? null : bounds.get(b + 1);
                    long n = compute(chunks, hour, to, (f, t, c) -> RollupSql.devices(f, t, c, first, before), out, proceed);
                    if (n < 0) {
                        return false;
                    }
                    rows += n;
                }
            }
        }
        store.write(out);
        store.markDone(day, started, rows);
        log.info("Hourly rollup finished: day={} rows={} elapsedMs={}", InfluxTime.iso(from), rows, clock.millis() - started);
        return true;
    }

    /** 重算有补传的设备，每次一批。返回算了几台，停下时为 -1。 */
    int late(long day, BooleanSupplier proceed) {
        Map<String, String> taken = late.take(day, props.lateDevices());
        if (taken.isEmpty()) {
            return 0;
        }
        long from = RollupTime.dayStart(day);
        List<String> devices = List.copyOf(taken.keySet());
        List<String> out = new ArrayList<>();
        if (compute(columns(), from, from + RollupTime.DAY, (f, t, c) -> RollupSql.devices(f, t, c, devices), out, proceed) < 0) {
            return -1;
        }
        store.write(out);
        late.done(day, taken);
        log.info("Hourly rollup updated for late data: day={} devices={}", InfluxTime.iso(from), taken.size());
        return taken.size();
    }

    /** 逐组测点查询，结果攒在 out 里、够多时写入（余下的由调用方写），返回算出多少条；停下时为 -1。 */
    private long compute(List<List<Column>> chunks, long from, long to, Source sql, List<String> out, BooleanSupplier proceed) {
        long rows = 0;
        long calculated = clock.millis();
        for (List<Column> chunk : chunks) {
            Map<Key, HourCell> cells = new LinkedHashMap<>();
            if (!collect(chunk, from, to, sql, cells, proceed)) {
                return -1;
            }
            rows += cells.size();
            cells.forEach((k, cell) -> out.add(RollupStore.line(k.hour, k.tenant, k.product, k.device, k.column, cell, calculated)));
            if (out.size() >= RollupStore.LINES_PER_WRITE) {
                store.write(out);
                out.clear();
            }
        }
        return rows;
    }

    /**
     * 查询一段时间并合并进 cells。时序文件互相重叠时查询要先排序去重，数据多了会超出时序库的查询内存而中途断开，
     * 因此失败后切小再查：先按小时，再按 10 分钟（一个时序文件的跨度），最后逐个测点；切到最小仍失败才算失败。
     *
     * @return 是否查完，停下时为 false
     */
    private boolean collect(List<Column> chunk, long from, long to, Source sql, Map<Key, HourCell> cells, BooleanSupplier proceed) {
        if (!proceed.getAsBoolean()) {
            return false;
        }
        List<Map<String, Object>> result;
        try {
            result = store.query(sql.query(from, to, chunk));
        } catch (UncheckedIOException | InfluxHttpException e) {
            long part = to - from > RollupTime.HOUR ? RollupTime.HOUR : FILE_SPAN;
            if (to - from > part) {
                for (long at = from; at < to; at += part) {
                    if (!collect(chunk, at, Math.min(to, at + part), sql, cells, proceed)) {
                        return false;
                    }
                }
                return true;
            }
            if (chunk.size() > 1) {
                for (Column c : chunk) {
                    if (!collect(List.of(c), from, to, sql, cells, proceed)) {
                        return false;
                    }
                }
                return true;
            }
            throw e;
        }
        for (Map<String, Object> row : result) {
            long hour = InfluxTime.epochMillis(row.get("t"));
            for (int i = 0; i < chunk.size(); i++) {
                HourCell cell = RollupSql.cell(row, i, chunk.get(i).type());
                if (cell != null) {
                    cells.merge(new Key(hour, (String) row.get("tenant_id"), (String) row.get("product_key"),
                            (String) row.get("device_key"), chunk.get(i)), cell, HourCell::plus);
                }
            }
        }
        return true;
    }

    /** 按时间段与测点生成查询。 */
    private interface Source {
        SqlQuery query(long from, long to, List<Column> columns);
    }

    /** 一条汇总的归属。 */
    private record Key(long hour, String tenant, String product, String device, Column column) {
    }

    /** 全部可汇总的测点，按配置分组。 */
    private List<List<Column>> columns() {
        List<Column> all = schema.all().entrySet().stream()
                .filter(e -> e.getValue() == ColumnType.FLOAT || e.getValue() == ColumnType.INTEGER || e.getValue() == ColumnType.BOOLEAN)
                .map(e -> new Column(e.getKey(), e.getValue())).sorted(java.util.Comparator.comparing(Column::name)).toList();
        List<List<Column>> chunks = new ArrayList<>();
        for (int i = 0; i < all.size(); i += props.columnsPerQuery()) {
            chunks.add(all.subList(i, Math.min(all.size(), i + props.columnsPerQuery())));
        }
        return chunks;
    }

    /** 把当天有数据的设备按 Key 分段，返回每段的第一台；没有数据为空，停下时为 null。 */
    private List<String> bounds(long from, BooleanSupplier proceed) {
        TreeSet<String> devices = new TreeSet<>();
        if (!devices(from, from + RollupTime.DAY, devices, proceed)) {
            return null;
        }
        List<String> bounds = new ArrayList<>();
        int i = 0;
        for (String device : devices) {
            if (i++ % props.devicesPerQuery() == 0) {
                bounds.add(device);
            }
        }
        return bounds;
    }

    /** 收集一段时间内有数据的设备。逐小时查，失败再切到 10 分钟：一次查整天同样会超出时序库的查询内存。停下时为 false。 */
    private boolean devices(long from, long to, Set<String> out, BooleanSupplier proceed) {
        long part = to - from > RollupTime.HOUR ? RollupTime.HOUR : FILE_SPAN;
        if (to - from <= RollupTime.HOUR) {
            if (!proceed.getAsBoolean()) {
                return false;
            }
            try {
                store.query(RollupSql.deviceKeys(from, to)).forEach(r -> out.add((String) r.get("device_key")));
                return true;
            } catch (UncheckedIOException | InfluxHttpException e) {
                if (to - from <= part) {
                    throw e;
                }
            }
        }
        for (long at = from; at < to; at += part) {
            if (!devices(at, Math.min(to, at + part), out, proceed)) {
                return false;
            }
        }
        return true;
    }
}
