package dev.conduit.server.rollup;

import dev.conduit.server.rollup.RollupSql.Column;
import dev.conduit.server.telemetry.HistoryQueryBuilder.SqlQuery;
import dev.conduit.server.telemetry.InfluxSchema;
import dev.conduit.server.telemetry.InfluxSchema.ColumnType;
import dev.conduit.server.telemetry.InfluxTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * 计算小时汇总：整天（全部设备）与补传（指定设备的一天）。写入按同一时刻覆盖，中途停下后重做不会重复。
 */
@Component
class RollupWorker {

    private static final Logger log = LoggerFactory.getLogger(RollupWorker.class);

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
        List<String> bounds = bounds(from);
        List<String> out = new ArrayList<>();
        long rows = 0;
        if (!bounds.isEmpty()) {
            for (long hour = from; hour < from + RollupTime.DAY; hour += RollupTime.HOUR) {
                long to = hour + RollupTime.HOUR;
                long at = hour;
                for (int b = 0; b < bounds.size(); b++) {
                    String first = b == 0 ? null : bounds.get(b);
                    String before = b + 1 == bounds.size() ? null : bounds.get(b + 1);
                    long n = compute(chunks, c -> RollupSql.devices(at, to, c, first, before), out, proceed);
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
        if (compute(columns(), c -> RollupSql.devices(from, from + RollupTime.DAY, c, devices), out, proceed) < 0) {
            return -1;
        }
        store.write(out);
        late.done(day, taken);
        log.info("Hourly rollup updated for late data: day={} devices={}", InfluxTime.iso(from), taken.size());
        return taken.size();
    }

    /** 逐组测点查询，结果攒在 out 里、够多时写入（余下的由调用方写），返回算出多少条；停下时为 -1。 */
    private long compute(List<List<Column>> chunks, Function<List<Column>, SqlQuery> sql, List<String> out, BooleanSupplier proceed) {
        long rows = 0;
        for (List<Column> chunk : chunks) {
            if (!proceed.getAsBoolean()) {
                return -1;
            }
            for (Map<String, Object> row : store.query(sql.apply(chunk))) {
                long hour = InfluxTime.epochMillis(row.get("t"));
                for (int i = 0; i < chunk.size(); i++) {
                    HourCell cell = RollupSql.cell(row, i, chunk.get(i).type());
                    if (cell != null) {
                        rows++;
                        out.add(RollupStore.line(hour, (String) row.get("tenant_id"), (String) row.get("product_key"),
                                (String) row.get("device_key"), chunk.get(i), cell));
                    }
                }
            }
            if (out.size() >= RollupStore.LINES_PER_WRITE) {
                store.write(out);
                out.clear();
            }
        }
        return rows;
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

    /** 把当天有数据的设备按 Key 分段，返回每段的第一台；没有数据为空。 */
    private List<String> bounds(long from) {
        List<Map<String, Object>> devices = store.query(RollupSql.deviceKeys(from, from + RollupTime.DAY));
        List<String> bounds = new ArrayList<>();
        for (int i = 0; i < devices.size(); i += props.devicesPerQuery()) {
            bounds.add((String) devices.get(i).get("device_key"));
        }
        return bounds;
    }
}
