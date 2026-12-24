package dev.conduit.server.export;

import dev.conduit.server.web.Texts;
import dev.conduit.server.web.Localized;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceExportRow;
import dev.conduit.server.device.DeviceFilter;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.DeviceService.ExportIds;
import dev.conduit.server.device.DeviceSort;
import dev.conduit.server.organization.OrganizationScope;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.web.ApiException;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 设备 CSV 导出（V0.6-B spec 4.2）：经 {@link DeviceService#exportIds} 取与列表同一筛选与排序的设备 id（含 online / reported 的内存筛选），
 * 超过 {@code conduit.export.max-rows} 整次拒绝；再每 1,000 台一批，用一次带 join 的明细查询（{@link DeviceMapper#selectExportRows}）
 * 与一次 Redis 批量读取（在线状态、最近上报）写出。不经设备视图构建。
 * <p>Redis 不可用：请求带 online / reported 筛选时 503（同列表）；否则在线、最近上报两列留空，并在响应头
 * {@code X-Conduit-Partial: presence} 标明（只能在写出前判断：以第一批的读取结果为准，之后某批读取失败按写出途中出错中断连接）。
 */
@Component
public class DeviceExporter {

    private static final Logger log = LoggerFactory.getLogger(DeviceExporter.class);

    /** 列数（两种语言的列头列数、顺序相同）。 */
    private static final int COLUMNS = 14;
    static final int CHUNK = 1000;
    /** Redis 不可用、在线相关列为空时的响应头。 */
    public static final String PARTIAL_HEADER = "X-Conduit-Partial";

    private final DeviceService devices;
    private final DeviceMapper mapper;
    private final PresenceStore presence;
    private final LatestValueStore latest;
    private final ExportProperties properties;
    private final Clock clock;
    private final Texts texts;

    public DeviceExporter(DeviceService devices, DeviceMapper mapper, PresenceStore presence, LatestValueStore latest,
                          ExportProperties properties, Clock clock, Texts texts) {
        this.texts = texts;
        this.devices = devices;
        this.mapper = mapper;
        this.presence = presence;
        this.latest = latest;
        this.properties = properties;
        this.clock = clock;
    }

    /** 每批台数；测试可调小以覆盖多批（同包可见）。 */
    volatile int chunkSize = CHUNK;

    /** 一批设备的在线状态与最近上报（按 deviceKey）；Redis 不可用时整体为 null。 */
    public record PresenceBatch(Map<String, Presence> presence, Map<String, Long> lastReports) {
    }

    /** {@link #writeRows} 读取在线状态的方式。 */
    public enum PresenceMode {
        /** 每批读 Redis，读失败抛出（HTTP 导出：写出途中出错中断连接）。 */
        READ,
        /** 不读 Redis，在线与最近上报两列全部为空（HTTP 导出写出前已判定 Redis 不可用）。 */
        SKIP,
        /** 每批读 Redis，某批读失败后本批与之后各批两列为空、不再读（V0.6-C 报表：Redis 不可用时照常生成）。 */
        READ_OR_SKIP
    }

    /** 写出一行后的回调（V0.6-C 报表在写行的同一遍中累计摘要）。 */
    @FunctionalInterface
    public interface RowListener {
        /**
         * 一台设备的行已写出。
         *
         * @param presence 该设备所在批的在线状态；null = 不可用（两列为空）
         */
        void onRow(DeviceExportRow device, PresenceBatch presence);
    }

    /**
     * 导出调用者可见、符合筛选的设备。
     *
     * @throws ApiException 400 筛选非法 / {@code EXPORT_TOO_LARGE}、404 产品不存在、503 带在线筛选而 Redis 不可用（都在写出之前）
     */
    public void export(DeviceFilter filter, OrganizationScope scope, DeviceSort sort, ZoneId zone, String user,
                       HttpServletResponse response) {
        long started = System.nanoTime();
        ExportIds ids = devices.exportIds(filter, scope, sort, properties.maxRows());
        if (ids.total() > properties.maxRows()) {
            throw ExportSupport.tooLarge(ids.total(), properties.maxRows());
        }
        List<List<Long>> chunks = chunks(ids.ids());
        // 第一批在写出前读取：决定是否标「部分列」，带在线筛选时 Redis 不可用仍按 503 返回
        List<DeviceExportRow> firstRows = chunks.isEmpty() ? List.of() : rows(chunks.getFirst());
        PresenceBatch firstPresence = null;
        boolean presenceAvailable = true;
        if (!firstRows.isEmpty()) {
            try {
                firstPresence = readPresence(firstRows);
            } catch (DataAccessException e) {
                if (filter.needsRedis()) {
                    log.warn("Redis unavailable for device export with presence filters", e);
                    throw ApiException.unavailable("PRESENCE_UNAVAILABLE");
                }
                log.warn("Redis unavailable for device export, presence columns left empty: {}", e.toString());
                presenceAvailable = false;
            }
        }
        if (!presenceAvailable) {
            response.setHeader(PARTIAL_HEADER, "presence");
        }
        Localized t = texts.current();
        ExportSupport.attachment(response, t.get("csv.file.device"), clock.instant(), zone);
        PresenceMode mode = presenceAvailable ? PresenceMode.READ : PresenceMode.SKIP;
        PresenceBatch first = firstPresence;
        ExportSupport.write(response, "device", user, started,
                csv -> writeRows(chunks, firstRows, first, zone, csv, mode, null, t));
    }

    /**
     * 写表头与各行（HTTP 导出与 V0.6-C 设备状态报表共用）：每 1,000 台一批，一次带 join 的明细查询与（按 {@code mode}）一次
     * Redis 批量读取。查询期间被删除的设备不输出。调用方须已在写出之前完成上限判断。
     *
     * @param ids      {@link DeviceService#exportIds} 的结果（按列表顺序的 id）
     * @param zone     时间列时区
     * @param csv      写出目标
     * @param mode     在线状态读取方式
     * @param listener 每写出一行回调一次；可为 null
     * @param t        列名与状态的语言（导出为请求语言，报表为报表语言）
     * @return 数据行数（不含表头）
     * @throws IOException         写出失败
     * @throws DataAccessException {@link PresenceMode#READ} 下读 Redis 失败；明细查询失败
     */
    public long writeRows(ExportIds ids, ZoneId zone, CsvWriter csv, PresenceMode mode, RowListener listener,
                          Localized t) throws IOException {
        return writeRows(chunks(ids.ids()), null, null, zone, csv, mode, listener, t);
    }

    /**
     * 同 {@link #writeRows(ExportIds, ZoneId, CsvWriter, PresenceMode, RowListener, Localized)}；HTTP 导出在写出前已读过第一批的明细与在线状态，
     * 经 {@code firstRows} / {@code firstPresence} 传入、不再重读（{@code firstRows} 为 null 表示没有预读）。
     */
    private long writeRows(List<List<Long>> chunks, List<DeviceExportRow> firstRows, PresenceBatch firstPresence,
                           ZoneId zone, CsvWriter csv, PresenceMode mode, RowListener listener, Localized t)
            throws IOException {
        csv.row(header(t));
        long written = 0;
        boolean read = mode != PresenceMode.SKIP;
        for (int i = 0; i < chunks.size(); i++) {
            boolean prefetched = i == 0 && firstRows != null;
            List<DeviceExportRow> rows = prefetched ? firstRows : rows(chunks.get(i));
            PresenceBatch p = null;
            if (prefetched) {
                p = read ? firstPresence : null;
            } else if (read && !rows.isEmpty()) {
                if (mode == PresenceMode.READ) {
                    p = readPresence(rows);
                } else {
                    try {
                        p = readPresence(rows);
                    } catch (DataAccessException e) {
                        log.warn("Redis unavailable while writing device rows, presence columns left empty: {}",
                                e.toString());
                        read = false;
                    }
                }
            }
            for (DeviceExportRow r : rows) {
                csv.row(row(r, p, zone, t));
                written++;
                if (listener != null) {
                    listener.onRow(r, p);
                }
            }
        }
        return written;
    }

    /** 按 {@link #chunkSize} 切分 id 列表。 */
    private List<List<Long>> chunks(List<Long> ids) {
        int size = chunkSize;
        List<List<Long>> chunks = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += size) {
            chunks.add(ids.subList(i, Math.min(i + size, ids.size())));
        }
        return chunks;
    }

    /** 一批 id 的明细，按 id 列表的顺序排列；查询期间被删除的设备不在其中。 */
    private List<DeviceExportRow> rows(List<Long> ids) {
        Map<Long, DeviceExportRow> byId = mapper.selectExportRows(ids).stream()
                .collect(Collectors.toMap(DeviceExportRow::getId, Function.identity()));
        List<DeviceExportRow> ordered = new ArrayList<>(ids.size());
        for (Long id : ids) {
            DeviceExportRow r = byId.get(id);
            if (r != null) {
                ordered.add(r);
            }
        }
        return ordered;
    }

    private PresenceBatch readPresence(List<DeviceExportRow> rows) {
        List<String> keys = rows.stream().map(DeviceExportRow::getDeviceKey).toList();
        return new PresenceBatch(presence.getAll(keys), latest.lastReportTimes(keys));
    }

    /** 列头（spec 4.2）；V0.6-C 设备状态报表复用。 */
    public static List<String> header(Localized t) {
        return t.list("csv.device.header");
    }

    /** 设备状态名称；不认识的原样返回。 */
    private static String status(String s, Localized t) {
        return switch (s == null ? "" : s) {
            case Device.ENABLED -> t.get("csv.device.status.ENABLED");
            case Device.DISABLED -> t.get("csv.device.status.DISABLED");
            case Device.RETIRED -> t.get("csv.device.status.RETIRED");
            default -> s;
        };
    }

    /** 一台设备的 CSV 行（列顺序同 {@link #header}）；{@code p} 为 null 时在线与最近上报两列为空。V0.6-C 报表复用。 */
    public static List<String> row(DeviceExportRow d, PresenceBatch p, ZoneId zone, Localized t) {
        List<String> r = new ArrayList<>(COLUMNS);
        r.add(d.getDeviceKey());
        r.add(d.getName());
        r.add(d.getProductName());
        r.add(d.getProductKey());
        r.add(status(d.getStatus(), t));
        if (p == null) {
            r.add(null);
        } else {
            Presence online = p.presence().get(d.getDeviceKey());
            r.add(online != null && online.online() ? t.get("csv.device.online") : t.get("csv.device.offline"));
        }
        r.add(d.getGatewayDeviceId() == null ? t.get("csv.device.direct") : t.get("csv.device.viaGateway"));
        r.add(d.getGatewayKey());
        r.add(d.getProjectName());
        r.add(d.getSiteName());
        r.add(d.getAssetName());
        r.add(d.getFirmwareVersion());
        Long last = p == null ? null : p.lastReports().get(d.getDeviceKey());
        r.add(last == null ? null : ExportSupport.time(last, zone));
        r.add(ExportSupport.time(d.getCreatedAt(), zone));
        return r;
    }
}
