package dev.conduit.server.export;

import dev.conduit.server.device.DeviceDtos.DeviceView;
import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryQueryBuilder.AggColumn;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.HistoryRequest;
import dev.conduit.server.telemetry.HistoryService;
import dev.conduit.server.telemetry.HistoryService.Resolved;
import dev.conduit.server.telemetry.InfluxTime;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.web.ApiException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 单设备历史 CSV 导出（V0.6-B spec 4.4）。测点解析与 InfluxDB 错误映射复用 {@link HistoryService}（文本测点 400、
 * 503 / 500 / {@code HISTORY_SCAN_LIMIT}），SQL 由 {@link HistoryQueryBuilder} 生成：列名只用 {@link dev.conduit.server.telemetry.InfluxSchema}
 * 确认存在的标识符，其余一律参数化。
 * <ul>
 *   <li>原始（{@code raw}）：宽表，每个时刻一行，只输出所请求测点至少一个有值的时刻。先计数，超过
 *   {@code conduit.export.max-history-rows} 整次拒绝；再按时间游标分段读取（每段 ≤ 50,000 行），不整表进内存。</li>
 *   <li>聚合（{@code 1m} {@code 5m} {@code 15m} {@code 1h} {@code 1d}）：{@code date_bin} 原点 1970、对齐 UTC（{@code 1d} 为 UTC 日）；
 *   按 {@link #estimateBuckets} 预判行数；[floor(from), to) 内每个桶都输出一行，无样本的桶各列为空（与曲线断线一致）。</li>
 * </ul>
 * 缺测一律为空单元格、不写 0；数值原样写出（不按物模型小数位舍入），布尔写 true / false，枚举另附名称列。
 * 计数与首段（聚合为全部）查询在写出任何字节之前完成，InfluxDB 错误可照常返回错误码；之后的分段出错只能中断连接。
 */
@Component
public class HistoryExporter {

    /** 原始导出每段最多行数。 */
    static final int SEGMENT = 50_000;

    /** 聚合粒度参数 → 桶宽；{@code raw} 不在其中（原始模式）。 */
    private static final Map<String, Duration> BUCKETS = Map.of(
            "1m", Duration.ofMinutes(1), "5m", Duration.ofMinutes(5), "15m", Duration.ofMinutes(15),
            "1h", Duration.ofHours(1), "1d", Duration.ofDays(1));

    private final HistoryService history;
    private final ExportProperties properties;
    private final Clock clock;

    /** 原始导出每段行数；测试可调小以覆盖多段游标（同包可见）。 */
    volatile int segmentRows = SEGMENT;

    public HistoryExporter(HistoryService history, ExportProperties properties, Clock clock) {
        this.history = history;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 解析 {@code bucket} 参数。
     *
     * @return 桶宽；null、空串或 {@code raw} 为 null（原始模式）
     * @throws ApiException 400 {@code INVALID_BUCKET}：不是 raw、1m、5m、15m、1h、1d 之一（区分大小写）
     */
    public static Duration parseBucket(String bucket) {
        if (bucket == null || bucket.isEmpty() || bucket.equals("raw")) {
            return null;
        }
        Duration width = BUCKETS.get(bucket);
        if (width == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "bucket 须为 raw、1m、5m、15m、1h、1d 之一", "INVALID_BUCKET");
        }
        return width;
    }

    /**
     * 聚合导出的行数：从 from 所在桶的起点（原点 1970 向下取整）到 to（不含）的桶数，与实际输出的行数一致。
     *
     * @param from   起点毫秒（含）
     * @param to     终点毫秒（不含），须大于 from
     * @param bucket 桶宽
     */
    public static long estimateBuckets(long from, long to, Duration bucket) {
        long width = bucket.toMillis();
        long first = Math.floorDiv(from, width) * width;
        return Math.ceilDiv(to - first, width);
    }

    /**
     * 导出一台设备若干测点的历史。
     *
     * @param tenantId 当前租户（SQL 参数）
     * @param device   已在 telemetry.history.read 范围内查到的设备
     * @param model    产品物模型（按标识索引，可为空）
     * @param request  已校验的测点（1～8 个）与时间范围（1 分钟～30 天）
     * @param bucket   桶宽，null 为原始
     * @param zone     时间列时区
     * @param user     操作人用户名（日志用）
     * @throws ApiException 400 文本测点 / {@code EXPORT_TOO_LARGE} / {@code HISTORY_SCAN_LIMIT}、503、500，都在写出之前
     */
    public void export(long tenantId, DeviceView device, Map<String, PropertySpec> model, HistoryRequest request,
                       Duration bucket, ZoneId zone, String user, HttpServletResponse response) {
        long started = System.nanoTime();
        List<Resolved> props = history.resolveAll(request.properties(), model);
        int[] index = new int[props.size()];
        List<Resolved> present = new ArrayList<>();
        for (int i = 0; i < props.size(); i++) {
            index[i] = props.get(i).exists() ? present.size() : -1;
            if (props.get(i).exists()) {
                present.add(props.get(i));
            }
        }
        List<String> ids = present.stream().map(Resolved::identifier).toList();
        Scope scope = new Scope(tenantId, device.productKey(), device.deviceKey(), request.from(), request.to());
        int limit = properties.maxHistoryRows();
        String detail = " deviceKey=" + device.deviceKey() + " bucket=" + (bucket == null ? "raw" : label(bucket));
        List<String> header = header(props, bucket != null);

        if (bucket != null) {
            long total = estimateBuckets(request.from(), request.to(), bucket);
            if (total > limit) {
                throw ExportSupport.tooLarge(total, limit);
            }
            Map<Long, Map<String, Object>> byBucket = new HashMap<>();
            if (!present.isEmpty()) {
                List<AggColumn> columns = present.stream().map(r -> new AggColumn(r.identifier(), r.state())).toList();
                for (Map<String, Object> row : history.execute(
                        HistoryQueryBuilder.aggregate(scope, columns, bucket.getSeconds()))) {
                    byBucket.put(InfluxTime.epochMillis(row.get("t")), row);
                }
            }
            ExportSupport.attachment(response, "历史-" + device.deviceKey(), clock.instant(), zone);
            long width = bucket.toMillis();
            ExportSupport.write(response, "history", detail, user, started, csv -> {
                csv.row(header);
                long rows = 0;
                for (long ts = Math.floorDiv(request.from(), width) * width; ts < request.to(); ts += width) {
                    csv.row(line(ts, zone, cells(props, index, true, byBucket.get(ts))));
                    rows++;
                }
                return rows;
            });
            return;
        }

        List<Map<String, Object>> firstSegment = List.of();
        int size = segmentRows;
        if (!present.isEmpty()) {
            long total = count(history.execute(HistoryQueryBuilder.rawRowCount(scope, ids)));
            if (total > limit) {
                throw ExportSupport.tooLarge(total, limit);
            }
            if (total > 0) {
                firstSegment = history.execute(HistoryQueryBuilder.rawSegment(scope, ids, null, Math.min(size, limit)));
            }
        }
        ExportSupport.attachment(response, "历史-" + device.deviceKey(), clock.instant(), zone);
        List<Map<String, Object>> first = firstSegment;
        ExportSupport.write(response, "history", detail, user, started, csv -> {
            csv.row(header);
            long rows = 0;
            List<Map<String, Object>> segment = first;
            while (!segment.isEmpty()) {
                long last = 0;
                for (Map<String, Object> row : segment) {
                    last = InfluxTime.epochMillis(row.get("time"));
                    csv.row(line(last, zone, cells(props, index, false, row)));
                    rows++;
                }
                // 段不满即到尾；另以上限为安全界（计数之后新写入的点可能使行数略多于计数，但不超过上限）
                if (segment.size() < size || rows >= limit) {
                    break;
                }
                segment = history.execute(HistoryQueryBuilder.rawSegment(scope, ids, last,
                        (int) Math.min(size, limit - rows)));
            }
            return rows;
        });
    }

    /**
     * 列头：{@code 时间}，然后每个测点 {@code <名称>[<标识>](<单位>)}（无单位省略括号；没有物模型时只写标识）。
     * 聚合时数值测点（含类型未知的）拆为「 平均」「 最小」「 最大」三列；枚举另附「 名称」列（原始与聚合相同）；布尔一列。
     *
     * @param props     按请求顺序的测点
     * @param aggregate 是否聚合
     */
    static List<String> header(List<Resolved> props, boolean aggregate) {
        List<String> header = new ArrayList<>();
        header.add("时间");
        for (Resolved r : props) {
            String title = title(r);
            if (aggregate && !r.state()) {
                header.add(title + " 平均");
                header.add(title + " 最小");
                header.add(title + " 最大");
            } else {
                header.add(title);
                if (r.dataType() == DataType.ENUM) {
                    header.add(title + " 名称");
                }
            }
        }
        return header;
    }

    /**
     * 一行的测点单元格（不含时间列），列顺序同 {@link #header}。
     *
     * @param props     按请求顺序的测点
     * @param index     每个测点在查询列中的位置（别名序号），列不存在为 -1（整列为空）
     * @param aggregate 是否聚合
     * @param row       查询结果行；null 表示该时刻 / 桶没有任何样本（全部为空）
     */
    static List<String> cells(List<Resolved> props, int[] index, boolean aggregate, Map<String, Object> row) {
        List<String> cells = new ArrayList<>();
        for (int i = 0; i < props.size(); i++) {
            Resolved r = props.get(i);
            int q = index[i];
            boolean has = row != null && q >= 0;
            if (aggregate && !r.state()) {
                cells.add(has ? format(row.get(HistoryQueryBuilder.avgAlias(q))) : null);
                cells.add(has ? format(row.get(HistoryQueryBuilder.minAlias(q))) : null);
                cells.add(has ? format(row.get(HistoryQueryBuilder.maxAlias(q))) : null);
                continue;
            }
            Object value = !has ? null
                    : row.get(aggregate ? HistoryQueryBuilder.lastAlias(q) : HistoryQueryBuilder.valueAlias(q));
            cells.add(format(value));
            if (r.dataType() == DataType.ENUM) {
                cells.add(enumName(r.spec(), value));
            }
        }
        return cells;
    }

    /**
     * 单元格取值：null 为空单元格（缺测不写 0）；布尔 true / false；浮点按存储值写出完整十进制（不舍入、不用科学计数法，
     * 去掉末尾的 0，如 220.0 → 220、1.0E-5 → 0.00001），NaN / 无穷原样；整数原样。
     */
    static String format(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return String.valueOf(d);
            }
            return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        return String.valueOf(value);
    }

    /** 枚举项名称；值缺失、不是整数或物模型里没有该项时为 null。 */
    private static String enumName(PropertySpec spec, Object value) {
        if (spec == null || spec.enumLabels() == null || !(value instanceof Number n)) {
            return null;
        }
        double d = n.doubleValue();
        if (d != Math.rint(d)) {
            return null;
        }
        return spec.enumLabels().get(n.longValue());
    }

    /** 测点列标题。 */
    private static String title(Resolved r) {
        PropertySpec spec = r.spec();
        if (spec == null || spec.name() == null || spec.name().isBlank()) {
            return r.identifier();
        }
        String unit = spec.unit() == null || spec.unit().isBlank() ? "" : "(" + spec.unit() + ")";
        return spec.name() + "[" + r.identifier() + "]" + unit;
    }

    /** 时间列 + 测点单元格。 */
    private static List<String> line(long ts, ZoneId zone, List<String> cells) {
        List<String> line = new ArrayList<>(cells.size() + 1);
        line.add(ExportSupport.time(ts, zone));
        line.addAll(cells);
        return line;
    }

    /** 计数结果行中的 n；无结果为 0。 */
    private static long count(List<Map<String, Object>> rows) {
        return rows.isEmpty() || !(rows.getFirst().get("n") instanceof Number n) ? 0 : n.longValue();
    }

    /** 桶宽的参数写法（日志用）。 */
    private static String label(Duration bucket) {
        return BUCKETS.entrySet().stream().filter(e -> e.getValue().equals(bucket)).map(Map.Entry::getKey)
                .findFirst().orElse(bucket.toString());
    }
}
