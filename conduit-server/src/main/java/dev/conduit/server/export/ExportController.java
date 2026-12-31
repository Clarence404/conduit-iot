package dev.conduit.server.export;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.device.DeviceDtos.DeviceView;
import dev.conduit.server.device.DeviceFilter;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.DeviceSort;
import dev.conduit.server.organization.OrganizationScope;
import dev.conduit.server.organization.OrganizationScopeResolver;
import dev.conduit.server.telemetry.HistoryRequest;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import dev.conduit.server.web.ApiException;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Map;

/**
 * CSV 导出接口（V0.6-B spec 4）：同步流式写响应，参数与对应列表接口相同（不分页）另加 {@code tz}。
 * <ul>
 *   <li>{@code GET /api/v1/device-exports}：权限 device.read。不放在 {@code /devices/} 下，避免与 Key 为 {@code export} 的设备冲突。</li>
 *   <li>{@code GET /api/v1/alarms/export}：权限 alarm.read。字面路径优先于 {@code /alarms/{id}}。</li>
 *   <li>{@code GET /api/v1/telemetry/history/export}：权限 telemetry.history.read。不放在 {@code /devices/} 下（网关的 history
 *   规则只认设备子资源的 6 段路径）；设备在该权限范围内按 Key 查询，不存在或范围外 404（同历史查询）。</li>
 * </ul>
 * 网关把两者登记为集合读入口（缺权限 403、只读模式放行），范围由同一拦截器施加。校验顺序：时区与筛选参数 400 →
 * 并发名额 429 {@code EXPORT_BUSY} → 计数超上限 400 {@code EXPORT_TOO_LARGE}，全部在写出任何字节之前。
 */
@RestController
public class ExportController {

    private final DeviceExporter deviceExporter;
    private final AlarmExporter alarmExporter;
    private final HistoryExporter historyExporter;
    private final ExportGate gate;
    private final OrganizationScopeResolver scopes;
    private final DeviceService devices;
    private final ThingModelCache thingModels;
    private final Clock clock;

    public ExportController(DeviceExporter deviceExporter, AlarmExporter alarmExporter, HistoryExporter historyExporter,
                            ExportGate gate, OrganizationScopeResolver scopes, DeviceService devices,
                            ThingModelCache thingModels, Clock clock) {
        this.deviceExporter = deviceExporter;
        this.alarmExporter = alarmExporter;
        this.historyExporter = historyExporter;
        this.gate = gate;
        this.scopes = scopes;
        this.devices = devices;
        this.thingModels = thingModels;
        this.clock = clock;
    }

    /** 设备导出：参数同 {@code GET /api/v1/devices}（不含分页）。 */
    @Tag(name = "设备导出")
    @GetMapping("/api/v1/device-exports")
    public void devices(@AuthenticationPrincipal AuthPrincipal actor,
                        @RequestParam(required = false) String productKey,
                        @RequestParam(required = false) String keyword,
                        @RequestParam(required = false) String status,
                        @RequestParam(required = false) String online,
                        @RequestParam(required = false) String reported,
                        @RequestParam(required = false) String createdFrom,
                        @RequestParam(required = false) String createdTo,
                        @RequestParam(required = false) String access,
                        @RequestParam(required = false) String protocol,
                        @RequestParam(required = false) String projectCode,
                        @RequestParam(required = false) String siteCode,
                        @RequestParam(required = false) String assetCode,
                        @RequestParam(required = false) Boolean includeDescendants,
                        @RequestParam(required = false) String sort,
                        @RequestParam(required = false) String tz,
                        HttpServletResponse response) {
        ZoneId zone = ExportSupport.zone(tz);
        DeviceFilter filter = DeviceFilter.parse(productKey, keyword, status, online, reported, createdFrom, createdTo,
                access, protocol);
        DeviceSort order = DeviceSort.parse(sort);
        OrganizationScope scope = scopes.resolve(projectCode, siteCode, assetCode, includeDescendants);
        try (ExportGate.Permit permit = gate.acquire()) {
            deviceExporter.export(filter, scope, order, zone, actor.username(), response);
        }
    }

    /** 告警导出：参数同 {@code GET /api/v1/alarms}（不含分页）。 */
    @Tag(name = "告警")
    @GetMapping("/api/v1/alarms/export")
    public void alarms(@AuthenticationPrincipal AuthPrincipal actor,
                       @RequestParam(required = false) String state,
                       @RequestParam(required = false) String severity,
                       @RequestParam(required = false) String type,
                       @RequestParam(required = false) String productKey,
                       @RequestParam(required = false) String deviceKey,
                       @RequestParam(required = false) Long from,
                       @RequestParam(required = false) Long to,
                       @RequestParam(required = false) String projectCode,
                       @RequestParam(required = false) String siteCode,
                       @RequestParam(required = false) String assetCode,
                       @RequestParam(required = false) Boolean includeDescendants,
                       @RequestParam(required = false) String assignee,
                       @RequestParam(required = false) String tz,
                       HttpServletResponse response) {
        ZoneId zone = ExportSupport.zone(tz);
        OrganizationScope scope = scopes.resolve(projectCode, siteCode, assetCode, includeDescendants);
        AlarmExporter.Filter filter = new AlarmExporter.Filter(state, severity, type, productKey, deviceKey, from, to,
                scope, assignee);
        try (ExportGate.Permit permit = gate.acquire()) {
            alarmExporter.export(actor, filter, zone, response);
        }
    }
    /**
     * 单设备历史导出（spec 4.4）。校验顺序：时区 400 → bucket 400 {@code INVALID_BUCKET} → 缺 deviceKey / from / to 400 →
     * 测点与跨度 400（同历史查询）→ 设备 404 → 并发名额 429 → 文本测点 400、行数超上限 400、时序库错误（在
     * {@link HistoryExporter} 中，写出之前）。
     *
     * @param deviceKey  设备 Key（必填）
     * @param properties 逗号分隔的测点，1～8 个
     * @param from       起点毫秒（含，必填）
     * @param to         终点毫秒（不含，必填），跨度 1 分钟～30 天
     * @param bucket     raw（缺省）、1m、5m、15m、1h、1d
     * @param tz         时间列时区，缺省 Asia/Shanghai
     */
    @Tag(name = "遥测")
    @GetMapping("/api/v1/telemetry/history/export")
    public void history(@AuthenticationPrincipal AuthPrincipal actor,
                        @RequestParam(required = false) String deviceKey,
                        @RequestParam(required = false) String properties,
                        @RequestParam(required = false) Long from,
                        @RequestParam(required = false) Long to,
                        @RequestParam(required = false) String bucket,
                        @RequestParam(required = false) String tz,
                        HttpServletResponse response) {
        ZoneId zone = ExportSupport.zone(tz);
        Duration width = HistoryExporter.parseBucket(bucket);
        if (deviceKey == null || deviceKey.isBlank()) {
            throw ApiException.badRequest("INVALID_REQUEST", "deviceKeyRequired");
        }
        if (from == null || to == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "fromToRequired");
        }
        HistoryRequest request = HistoryRequest.parse(properties, from, to, clock.millis());
        DeviceView device = devices.get(deviceKey);
        Map<String, PropertySpec> model = thingModels.find(device.productKey())
                .map(ProductProfile::properties).orElse(Map.of());
        try (ExportGate.Permit permit = gate.acquire()) {
            historyExporter.export(TenantContext.require(), device, model, request, width, zone, actor.username(),
                    response);
        }
    }
}
