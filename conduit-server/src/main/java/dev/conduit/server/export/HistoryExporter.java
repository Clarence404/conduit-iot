package dev.conduit.server.export;

import dev.conduit.server.web.Localized;
import dev.conduit.server.web.Texts;
import dev.conduit.server.device.DeviceDtos.DeviceView;
import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryQueryBuilder.AggColumn;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.HistoryRequest;
import dev.conduit.server.telemetry.HistoryService;
import dev.conduit.server.telemetry.HistoryService.Resolved;
import dev.conduit.server.telemetry.InfluxTime;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.web.ApiException;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;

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
    private final Texts texts;

    /** 原始导出每段行数；测试可调小以覆盖多段游标（同包可见）。 */
    volatile int segmentRows = SEGMENT;

    public HistoryExporter(HistoryService history, ExportProperties properties, Clock clock, Texts texts) {
        this.texts = texts;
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
            throw ApiException.badRequest("INVALID_BUCKET");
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
        int[] index = HistoryCells.presentIndex(props);
        List<Resolved> present = props.stream().filter(Resolved::exists).toList();
        List<String> ids = present.stream().map(Resolved::identifier).toList();
        Scope scope = new Scope(tenantId, device.productKey(), device.deviceKey(), request.from(), request.to());
        int limit = properties.maxHistoryRows();
        String detail = " deviceKey=" + device.deviceKey() + " bucket=" + (bucket == null ? "raw" : label(bucket));
        Localized t = texts.current();
        List<String> header = HistoryCells.header(props, bucket != null, t);
        String fileName = t.get("csv.file.history", device.deviceKey());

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
            ExportSupport.attachment(response, fileName, clock.instant(), zone);
            long width = bucket.toMillis();
            ExportSupport.write(response, "history", detail, user, started, csv -> {
                csv.row(header);
                long rows = 0;
                for (long ts = Math.floorDiv(request.from(), width) * width; ts < request.to(); ts += width) {
                    csv.row(line(ts, zone, HistoryCells.cells(props, index, true, byBucket.get(ts))));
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
        ExportSupport.attachment(response, fileName, clock.instant(), zone);
        List<Map<String, Object>> first = firstSegment;
        ExportSupport.write(response, "history", detail, user, started, csv -> {
            csv.row(header);
            long rows = 0;
            List<Map<String, Object>> segment = first;
            while (!segment.isEmpty()) {
                long last = 0;
                for (Map<String, Object> row : segment) {
                    last = InfluxTime.epochMillis(row.get("time"));
                    csv.row(line(last, zone, HistoryCells.cells(props, index, false, row)));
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
