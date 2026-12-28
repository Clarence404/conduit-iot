package dev.conduit.server.report;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.export.CsvWriter;
import dev.conduit.server.export.ExportProperties;
import dev.conduit.server.export.ExportSupport;
import dev.conduit.server.export.HistoryCells;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.report.ReportParams.TelemetryParams;
import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryQueryBuilder.AggColumn;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.HistoryService;
import dev.conduit.server.telemetry.HistoryService.Resolved;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 遥测报表（V0.6-C spec 3.3）：一个产品下 1～20 台设备、1～8 个测点的长表。
 * <ul>
 *   <li>列：{@code 时间, 设备Key, 设备名}，之后按聚合导出的列头规则（{@link HistoryCells#header} 去掉其自带的「时间」列）。</li>
 *   <li>桶：日报 1 小时，周报与月报 1 天，都按计划时区的本地时刻对齐——每台设备一条 {@code aggregateFrom(…, 3600, 周期起点)}
 *   小时查询，周 / 月报在 Java 中经 {@link TelemetryBuckets#mergeToDays} 归并到本地日（加权平均）。</li>
 *   <li><b>周期内每个桶每台设备都输出一行</b>（按设备配置顺序再按时间）；无样本的桶各测点列为空，从不写 0。</li>
 *   <li>设备在负责人 {@code telemetry.history.read} 上下文（调用方已设好）中按计划范围与产品查询；查不到的（已删除、移出范围、
 *   无权、换了产品）跳过，摘要写「N 台设备无权查看或已删除：…」。全部查不到时只有表头。</li>
 *   <li>InfluxDB 错误由 {@link HistoryService} 映射为 {@code ApiException}（503 可重试；400 / 500 记 QUERY_ERROR）。</li>
 * </ul>
 * 行数 = 桶数 × 设备数，仍按 {@code conduit.export.max-history-rows} 判断。
 */
@Component
public class TelemetryGenerator implements ReportGenerator {

    /** 查询的桶宽：1 小时。 */
    static final long HOUR_SECONDS = 3600;

    private final HistoryService history;
    private final ThingModelCache thingModels;
    private final ProductMapper products;
    private final DeviceMapper devices;
    private final ObjectMapper json;

    /** 行数上限，取自 {@code conduit.export.max-history-rows}；测试可调小（同包可见）。 */
    volatile int maxRows;

    public TelemetryGenerator(HistoryService history, ThingModelCache thingModels, ProductMapper products,
                              DeviceMapper devices, ExportProperties export, ObjectMapper json) {
        this.history = history;
        this.thingModels = thingModels;
        this.products = products;
        this.devices = devices;
        this.json = json;
        this.maxRows = export.maxHistoryRows();
    }

    @Override
    public ReportType type() {
        return ReportType.TELEMETRY;
    }

    @Override
    public Generated generate(GenerationContext ctx, CsvWriter csv) throws IOException {
        TelemetryParams params = (TelemetryParams) ReportGenerator.params(json, ReportType.TELEMETRY,
                ctx.definition().params());
        Instant start = ctx.run().getPeriodStart().toInstant();
        Instant end = ctx.run().getPeriodEnd().toInstant();
        boolean daily = ctx.definition().frequency() == ReportFrequency.DAILY;
        List<Instant> buckets = daily ? TelemetryBuckets.hourStarts(start, end)
                : TelemetryBuckets.localDayStarts(start, end, ctx.zone());

        List<Device> found = findDevices(params, ctx);
        List<String> missing = params.deviceKeys().stream()
                .filter(k -> found.stream().noneMatch(d -> d.getDeviceKey().equals(k))).toList();
        long total = (long) buckets.size() * found.size();
        int limit = maxRows;
        if (total > limit) {
            throw new RowLimitException(total, limit);
        }

        Map<String, PropertySpec> model = thingModels.find(params.productKey()).map(ProductProfile::properties)
                .orElse(Map.of());
        List<Resolved> props = history.resolveAll(params.properties(), model);
        int[] index = HistoryCells.presentIndex(props);
        List<AggColumn> columns = props.stream().filter(Resolved::exists)
                .map(r -> new AggColumn(r.identifier(), r.state())).toList();

        List<String> header = new ArrayList<>(ctx.texts().list("csv.telemetry.lead"));
        List<String> cellsHeader = HistoryCells.header(props, true, ctx.texts());
        header.addAll(cellsHeader.subList(1, cellsHeader.size()));
        csv.row(header);

        long tenantId = TenantContext.require();
        List<String> summary = new ArrayList<>();
        long rows = 0;
        for (Device d : found) {
            Map<Instant, Map<String, Object>> byBucket = Map.of();
            if (!columns.isEmpty()) {
                Scope scope = new Scope(tenantId, params.productKey(), d.getDeviceKey(), start.toEpochMilli(),
                        end.toEpochMilli());
                // 周期起点是整点时可以用小时汇总；半小时时区的本地 0 点与整点对不上，仍按起点现查
                List<Map<String, Object>> hourly = start.toEpochMilli() % (HOUR_SECONDS * 1000) == 0
                        ? history.aggregate(scope, columns, HOUR_SECONDS)
                        : history.execute(HistoryQueryBuilder.aggregateFrom(scope, columns, HOUR_SECONDS, start.toEpochMilli()));
                byBucket = daily ? TelemetryBuckets.byStart(hourly)
                        : TelemetryBuckets.mergeToDays(hourly, columns, buckets, end);
            }
            long withData = 0;
            for (Instant bucket : buckets) {
                Map<String, Object> row = byBucket.get(bucket);
                if (hasSample(row, columns)) {
                    withData++;
                }
                List<String> line = new ArrayList<>(header.size());
                line.add(ExportSupport.time(bucket.toEpochMilli(), ctx.zone()));
                line.add(d.getDeviceKey());
                line.add(d.getName());
                line.addAll(HistoryCells.cells(props, index, true, row));
                csv.row(line);
                rows++;
            }
            summary.add(ctx.texts().get("summary.telemetry.device", d.getName(), d.getDeviceKey(), withData,
                    buckets.size(), buckets.size() - withData));
        }
        if (!missing.isEmpty()) {
            summary.add(ctx.texts().get("summary.telemetry.missing", missing.size(), missing));
        }
        return new Generated(rows, String.join("\n", summary));
    }

    /**
     * 按配置顺序取得仍可用的设备：当前上下文（负责人的 telemetry.history.read）内可见、在计划范围内、属于参数中的产品。
     */
    private List<Device> findDevices(TelemetryParams params, GenerationContext ctx) {
        Product product = products.selectOne(new LambdaQueryWrapper<Product>()
                .eq(Product::getProductKey, params.productKey()));
        if (product == null) {
            return List.of();
        }
        LambdaQueryWrapper<Device> q = new LambdaQueryWrapper<Device>()
                .in(Device::getDeviceKey, params.deviceKeys())
                .eq(Device::getProductId, product.getId());
        if (ctx.scope().scope() != null) {
            ctx.scope().scope().applyTo(q);
        }
        Map<String, Device> byKey = devices.selectList(q).stream()
                .collect(Collectors.toMap(Device::getDeviceKey, Function.identity()));
        return params.deviceKeys().stream().map(byKey::get).filter(d -> d != null).toList();
    }

    /** 该桶是否至少有一个所请求测点有样本（数值列看条数，状态列看最后值）。 */
    private static boolean hasSample(Map<String, Object> row, List<AggColumn> columns) {
        if (row == null) {
            return false;
        }
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).state()) {
                if (row.get(HistoryQueryBuilder.lastAlias(i)) != null) {
                    return true;
                }
            } else if (row.get(HistoryQueryBuilder.countAlias(i)) instanceof Number n && n.longValue() > 0) {
                return true;
            }
        }
        return false;
    }
}
