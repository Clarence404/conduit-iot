package dev.conduit.server.rollup;

import dev.conduit.server.rollup.RollupSql.Column;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.HistoryQueryBuilder.SqlQuery;
import dev.conduit.server.telemetry.InfluxClient;
import dev.conduit.server.telemetry.InfluxProperties;
import dev.conduit.server.telemetry.InfluxSchema.ColumnType;
import dev.conduit.server.telemetry.InfluxTime;
import dev.conduit.server.telemetry.LineProtocol;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 汇总表与「哪天算好了」标记的读写，都在时序库。
 *
 * <p>标记不放 PostgreSQL：备份与恢复可以只针对历史数据，标记必须和汇总一起回到同一时刻，
 * 否则标记说算好了、汇总却不在，曲线会空一段。标记总在当天全部汇总写完之后才写。
 */
@Component
class RollupStore {

    private static final long CACHE_MILLIS = 30_000;
    /** 一次写多少条。每次写入要等时序库刷盘（缺省 1 秒），因此要攒够再写。 */
    static final int LINES_PER_WRITE = 20_000;
    /** 保留期边缘留的余量：按「当天开始」存的汇总比真实时刻早过期，快到期的日子改查原始数据。 */
    private static final long EDGE = RollupTime.HOUR;

    private final InfluxClient client;
    private final InfluxProperties props;
    private final LateData late;
    private final Clock clock;
    private final long retention;
    /** 天 → 开始计算的时刻。 */
    private volatile Map<Long, Long> days = Map.of();
    private volatile long loadedAt = Long.MIN_VALUE;

    RollupStore(InfluxClient client, InfluxProperties props, LateData late, Clock clock) {
        this.client = client;
        this.props = props;
        this.late = late;
        this.clock = clock;
        this.retention = DurationStyle.SIMPLE.parse(props.retention()).toMillis();
    }

    /** 汇总还在保留期内的最早一天。 */
    long oldestDay() {
        return RollupTime.dayOf(clock.millis() - retention + EDGE) + 1;
    }

    /** 已算好、可以使用的日子（天 → 开始计算的时刻）；最多 30 秒前的结果。 */
    Map<Long, Long> doneDays() {
        long now = clock.millis();
        if (loadedAt == Long.MIN_VALUE || now - loadedAt >= CACHE_MILLIS || now < loadedAt) {
            refresh();
        }
        return days;
    }

    /** 重新读取标记。 */
    void refresh() {
        long now = clock.millis();
        Map<Long, Long> result = new HashMap<>();
        // 表不存在时直接查会报错，先看有没有
        if (!client.querySql(props.database(), "SELECT table_name FROM information_schema.tables WHERE table_name = '"
                + RollupSql.DAYS + "'").isEmpty()) {
            long rebuildBefore = late.rebuildBefore();
            for (Map<String, Object> row : client.querySql(props.database(), "SELECT time, started FROM " + RollupSql.DAYS)) {
                long started = ((Number) row.get("started")).longValue();
                if (started >= rebuildBefore) {
                    // 重写的标记落盘前会与旧的同时查到，取较新的
                    result.merge(RollupTime.dayOf(InfluxTime.epochMillis(row.get("time"))), started, Math::max);
                }
            }
        }
        days = Map.copyOf(result);
        loadedAt = now;
    }

    /** 标记一天已算好。 */
    void markDone(long day, long started, long rows) {
        write(List.of(LineProtocol.line(RollupSql.DAYS, Map.of("kind", "hourly"), Map.of("started", started, "rows", rows),
                RollupTime.dayStart(day))));
        refresh();
    }

    /** 执行一条计算用的查询。 */
    List<Map<String, Object>> query(SqlQuery q) {
        return client.querySql(props.database(), q.sql(), q.params());
    }

    /** 写入行协议；任何一行被拒都视为失败（汇总的字段类型固定，被拒说明程序有错）。 */
    void write(List<String> lines) {
        for (int i = 0; i < lines.size(); i += LINES_PER_WRITE) {
            List<InfluxClient.LineError> errors = client.writeLines(props.database(),
                    lines.subList(i, Math.min(lines.size(), i + LINES_PER_WRITE)));
            if (!errors.isEmpty()) {
                throw new IllegalStateException("Rollup rows rejected: " + errors.getFirst());
            }
        }
    }

    /**
     * 每天先写一行占位数据，带上全部字段：时序库查询不存在的列会报错，而平台可能还没有开关量或整数测点。
     * 租户 0 不存在，任何查询都取不到它。
     */
    void writeSchemaRow(long day) {
        Map<String, Object> f = new LinkedHashMap<>();
        for (String d : List.of("sum", "fmin", "fmax", "flast")) {
            f.put(d, 0.0);
        }
        for (String l : List.of("n", "imin", "imax", "ilast", "last_ts", RollupSql.CALCULATED)) {
            f.put(l, 0L);
        }
        f.put("blast", false);
        write(List.of(line("0", "-", "-", "-", f, RollupTime.dayStart(day))));
    }

    /**
     * 一条汇总的行协议。
     *
     * @param calculated 计算时刻：同一条汇总重写后，新旧两行在落盘前会同时查到，读取时以它判断哪个是新的
     */
    static String line(long hour, String tenant, String product, String device, Column column, HourCell c, long calculated) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put(RollupSql.CALCULATED, calculated);
        f.put("n", c.n());
        f.put("last_ts", c.lastTs());
        switch (column.type()) {
            case BOOLEAN -> f.put("blast", c.last());
            case INTEGER -> {
                f.put("sum", c.sum());
                f.put("imin", c.min());
                f.put("imax", c.max());
                f.put("ilast", c.last());
            }
            default -> {
                f.put("sum", c.sum());
                f.put("fmin", c.min());
                f.put("fmax", c.max());
                f.put("flast", c.last());
            }
        }
        return line(tenant, product, device, column.name(), f, RollupTime.stored(hour));
    }

    private static String line(String tenant, String product, String device, String point, Map<String, Object> fields, long ts) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("tenant_id", tenant);
        tags.put("product_key", product);
        tags.put("device_key", device);
        tags.put(RollupSql.POINT, point);
        return LineProtocol.line(RollupSql.TABLE, tags, fields, ts);
    }

    /** 读一台设备在 [firstDay, lastDay] 的汇总：小时 → 按 columns 顺序的单元。 */
    TreeMap<Long, HourCell[]> read(Scope s, List<Column> columns, long firstDay, long lastDay) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("tenant", Long.toString(s.tenantId()));
        p.put("product", s.productKey());
        p.put("device", s.deviceKey());
        p.put("from", InfluxTime.iso(RollupTime.dayStart(firstDay)));
        p.put("to", InfluxTime.iso(RollupTime.dayStart(lastDay) + 24_000));
        List<String> any = new ArrayList<>();
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < columns.size(); i++) {
            any.add("$p" + i);
            p.put("p" + i, columns.get(i).name());
            index.put(columns.get(i).name(), i);
        }
        TreeMap<Long, HourCell[]> result = new TreeMap<>();
        Map<List<Object>, Long> newest = new HashMap<>();
        for (Map<String, Object> row : client.querySql(props.database(),
                RollupSql.SELECT_CELLS + " AND " + RollupSql.POINT + " IN (" + String.join(", ", any) + ")", p)) {
            int i = index.get((String) row.get(RollupSql.POINT));
            HourCell cell = stored(row, columns.get(i).type());
            long hour = RollupTime.hourOf(InfluxTime.epochMillis(row.get("time")));
            long calculated = row.get(RollupSql.CALCULATED) instanceof Number n ? n.longValue() : 0;
            // 时序库不会把刚写入、还没落盘的数据与已落盘的去重，重算过的小时会查到新旧两行
            if (cell != null && calculated >= newest.getOrDefault(List.<Object>of(hour, i), 0L)) {
                newest.put(List.of(hour, i), calculated);
                result.computeIfAbsent(hour, h -> new HourCell[columns.size()])[i] = cell;
            }
        }
        return result;
    }

    private static HourCell stored(Map<String, Object> row, ColumnType type) {
        long n = ((Number) row.get("n")).longValue();
        long ts = ((Number) row.get("last_ts")).longValue();
        return switch (type) {
            case BOOLEAN -> row.get("blast") == null ? null : new HourCell(n, null, null, null, row.get("blast"), ts);
            case INTEGER -> row.get("ilast") == null ? null : new HourCell(n, ((Number) row.get("sum")).doubleValue(),
                    RollupSql.number(row.get("imin"), type), RollupSql.number(row.get("imax"), type),
                    RollupSql.number(row.get("ilast"), type), ts);
            default -> row.get("flast") == null ? null : new HourCell(n, ((Number) row.get("sum")).doubleValue(),
                    RollupSql.number(row.get("fmin"), type), RollupSql.number(row.get("fmax"), type),
                    RollupSql.number(row.get("flast"), type), ts);
        };
    }
}
