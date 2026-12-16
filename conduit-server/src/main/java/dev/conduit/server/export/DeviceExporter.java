package dev.conduit.server.export;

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
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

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

    /** 列头（spec 4.2 原样）。 */
    static final List<String> HEADER = List.of("deviceKey", "名称", "产品", "产品Key", "状态", "在线", "接入方式", "网关Key",
            "项目", "站点", "资产", "固件版本", "最近上报", "创建时间");
    static final int CHUNK = 1000;
    /** Redis 不可用、在线相关列为空时的响应头。 */
    public static final String PARTIAL_HEADER = "X-Conduit-Partial";

    private static final Map<String, String> STATUS = Map.of(Device.ENABLED, "启用", Device.DISABLED, "停用",
            Device.RETIRED, "已退役");

    private final DeviceService devices;
    private final DeviceMapper mapper;
    private final PresenceStore presence;
    private final LatestValueStore latest;
    private final ExportProperties properties;
    private final Clock clock;

    public DeviceExporter(DeviceService devices, DeviceMapper mapper, PresenceStore presence, LatestValueStore latest,
                          ExportProperties properties, Clock clock) {
        this.devices = devices;
        this.mapper = mapper;
        this.presence = presence;
        this.latest = latest;
        this.properties = properties;
        this.clock = clock;
    }

    /** 一批设备的在线状态与最近上报；Redis 不可用时整体为 null。 */
    record PresenceBatch(Map<String, Presence> presence, Map<String, Long> lastReports) {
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
        List<List<Long>> chunks = new ArrayList<>();
        for (int i = 0; i < ids.ids().size(); i += CHUNK) {
            chunks.add(ids.ids().subList(i, Math.min(i + CHUNK, ids.ids().size())));
        }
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
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "在线状态暂不可用");
                }
                log.warn("Redis unavailable for device export, presence columns left empty: {}", e.toString());
                presenceAvailable = false;
            }
        }
        if (!presenceAvailable) {
            response.setHeader(PARTIAL_HEADER, "presence");
        }
        ExportSupport.attachment(response, "设备", clock.instant(), zone);
        boolean withPresence = presenceAvailable;
        PresenceBatch first = firstPresence;
        ExportSupport.write(response, "device", user, started, csv -> {
            csv.row(HEADER);
            long written = 0;
            for (int i = 0; i < chunks.size(); i++) {
                List<DeviceExportRow> rows = i == 0 ? firstRows : rows(chunks.get(i));
                PresenceBatch p = !withPresence ? null : i == 0 ? first : readPresence(rows);
                for (DeviceExportRow r : rows) {
                    csv.row(row(r, p, zone));
                    written++;
                }
            }
            return written;
        });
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

    /** 一台设备的 CSV 行（列顺序同 {@link #HEADER}）；{@code p} 为 null 时在线与最近上报两列为空。 */
    static List<String> row(DeviceExportRow d, PresenceBatch p, ZoneId zone) {
        List<String> r = new ArrayList<>(HEADER.size());
        r.add(d.getDeviceKey());
        r.add(d.getName());
        r.add(d.getProductName());
        r.add(d.getProductKey());
        r.add(STATUS.getOrDefault(d.getStatus(), d.getStatus()));
        if (p == null) {
            r.add(null);
        } else {
            Presence online = p.presence().get(d.getDeviceKey());
            r.add(online != null && online.online() ? "在线" : "离线");
        }
        r.add(d.getGatewayDeviceId() == null ? "直连" : "经网关");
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
