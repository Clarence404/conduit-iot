package dev.conduit.server.rollup;

import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.HistoryQueryBuilder.SqlQuery;
import dev.conduit.server.telemetry.InfluxSchema.ColumnType;
import dev.conduit.server.telemetry.InfluxTime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/**
 * 小时汇总的 SQL。<b>计算汇总与查询时补算原始数据用同一段聚合表达式</b>，因此两边拼起来的曲线与全部现算的一致。
 * 列名只接受合法标识符，其余取值一律经参数传入。
 */
final class RollupSql {

    static final String TABLE = "property_hourly";
    static final String DAYS = "property_hourly_day";
    /** 汇总表里测点名所在的标签。 */
    static final String POINT = "point";
    /** 计算时刻（毫秒）所在的字段。 */
    static final String CALCULATED = "calc";
    static final String SELECT_CELLS = "SELECT time, " + POINT + ", n, sum, fmin, fmax, imin, imax, flast, ilast, blast, last_ts, calc FROM "
            + TABLE + " WHERE tenant_id = $tenant AND product_key = $product AND device_key = $device"
            + " AND time >= $from AND time < $to";

    /** 一个要汇总的测点。 */
    record Column(String name, ColumnType type) {
    }

    private RollupSql() {
    }

    /** 一台设备在 [from, to) 内每小时的汇总（现算）。 */
    static SqlQuery live(Scope s, List<Column> columns) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("tenant", Long.toString(s.tenantId()));
        p.put("product", s.productKey());
        p.put("device", s.deviceKey());
        range(p, s.from(), s.to());
        return new SqlQuery("SELECT date_bin(INTERVAL '1 hour', time) AS t, " + cells(columns)
                + " FROM property WHERE tenant_id = $tenant AND product_key = $product AND device_key = $device"
                + " AND time >= $from AND time < $to GROUP BY 1", p);
    }

    /** 多台设备在 [from, to) 内每小时的汇总；设备按 Key 的区间 [first, before) 限定，null 表示不限。 */
    static SqlQuery devices(long from, long to, List<Column> columns, String first, String before) {
        Map<String, Object> p = new LinkedHashMap<>();
        range(p, from, to);
        String where = "";
        if (first != null) {
            where += " AND device_key >= $first";
            p.put("first", first);
        }
        if (before != null) {
            where += " AND device_key < $before";
            p.put("before", before);
        }
        return devices(columns, where, p);
    }

    /** 指定的几台设备在 [from, to) 内每小时的汇总（补传后重算用），同一时刻的重复数据只算一次。 */
    static SqlQuery devices(long from, long to, List<Column> columns, List<String> deviceKeys) {
        Map<String, Object> p = new LinkedHashMap<>();
        range(p, from, to);
        StringJoiner in = new StringJoiner(", ", " AND device_key IN (", ")");
        for (int i = 0; i < deviceKeys.size(); i++) {
            in.add("$d" + i);
            p.put("d" + i, deviceKeys.get(i));
        }
        return devices(columns, in.toString(), p, true);
    }

    private static SqlQuery devices(List<Column> columns, String where, Map<String, Object> params) {
        return devices(columns, where, params, false);
    }

    /**
     * @param distinct 先把同一设备同一时刻的多行合成一行。重发、重放的数据在落盘前会与原来的同时查到，
     *                 不合并的话条数与合计会多算，并永久留在汇总里
     */
    private static SqlQuery devices(List<Column> columns, String where, Map<String, Object> params, boolean distinct) {
        StringJoiner any = new StringJoiner(" OR ", " AND (", ")");
        columns.forEach(c -> any.add(HistoryQueryBuilder.quote(c.name()) + " IS NOT NULL"));
        return new SqlQuery("SELECT date_bin(INTERVAL '1 hour', time) AS t, tenant_id, product_key, device_key, " + cells(columns)
                + (distinct ? " FROM (SELECT time, tenant_id, product_key, device_key, " + merged(columns) : "")
                + " FROM property WHERE time >= $from AND time < $to" + where + any
                + (distinct ? " GROUP BY time, tenant_id, product_key, device_key)" : "") + " GROUP BY 1, 2, 3, 4", params);
    }

    private static String merged(List<Column> columns) {
        return columns.stream().map(c -> HistoryQueryBuilder.quote(c.name())).map(c -> "max(" + c + ") AS " + c)
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /** [from, to) 内有数据的设备。 */
    static SqlQuery deviceKeys(long from, long to) {
        Map<String, Object> p = new LinkedHashMap<>();
        range(p, from, to);
        return new SqlQuery("SELECT DISTINCT device_key FROM property WHERE time >= $from AND time < $to", p);
    }

    private static void range(Map<String, Object> p, long from, long to) {
        p.put("from", InfluxTime.iso(from));
        p.put("to", InfluxTime.iso(to));
    }

    /** 每个测点的聚合列，别名带序号：n 条数、s 合计、a 最小、b 最大、v 最后值、z 最后时刻。 */
    private static String cells(List<Column> columns) {
        StringJoiner j = new StringJoiner(", ");
        for (int i = 0; i < columns.size(); i++) {
            String c = HistoryQueryBuilder.quote(columns.get(i).name());
            j.add("count(" + c + ") AS n" + i);
            if (columns.get(i).type() != ColumnType.BOOLEAN) {
                j.add("sum(CAST(" + c + " AS DOUBLE)) AS s" + i).add("min(" + c + ") AS a" + i).add("max(" + c + ") AS b" + i);
            }
            j.add("selector_last(" + c + ", time)['value'] AS v" + i).add("selector_last(" + c + ", time)['time'] AS z" + i);
        }
        return j.toString();
    }

    /** 从 {@link #cells} 的结果行取第 i 个测点；该小时没有数据返回 null。 */
    static HourCell cell(Map<String, Object> row, int i, ColumnType type) {
        if (!(row.get("n" + i) instanceof Number n) || n.longValue() == 0) {
            return null;
        }
        long ts = InfluxTime.epochMillis(row.get("z" + i));
        Object last = row.get("v" + i);
        if (type == ColumnType.BOOLEAN) {
            return new HourCell(n.longValue(), null, null, null, last, ts);
        }
        return new HourCell(n.longValue(), ((Number) row.get("s" + i)).doubleValue(), number(row.get("a" + i), type),
                number(row.get("b" + i), type), number(last, type), ts);
    }

    /** 整数测点取 Long，其余取 Double：JSON 里的 5 与 5.0 不能混。 */
    static Number number(Object value, ColumnType type) {
        Number n = (Number) value;
        return type == ColumnType.INTEGER ? (Number) n.longValue() : (Number) n.doubleValue();
    }
}
