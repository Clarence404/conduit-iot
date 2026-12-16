package dev.conduit.server.export;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.device.DeviceFilter;
import dev.conduit.server.device.DeviceSort;
import dev.conduit.server.organization.OrganizationScope;
import dev.conduit.server.organization.OrganizationScopeResolver;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.ZoneId;

/**
 * CSV 导出接口（V0.6-B spec 4）：同步流式写响应，参数与对应列表接口相同（不分页）另加 {@code tz}。
 * <ul>
 *   <li>{@code GET /api/v1/device-exports}：权限 device.read。不放在 {@code /devices/} 下，避免与 Key 为 {@code export} 的设备冲突。</li>
 *   <li>{@code GET /api/v1/alarms/export}：权限 alarm.read。字面路径优先于 {@code /alarms/{id}}。</li>
 * </ul>
 * 网关把两者登记为集合读入口（缺权限 403、只读模式放行），范围由同一拦截器施加。校验顺序：时区与筛选参数 400 →
 * 并发名额 429 {@code EXPORT_BUSY} → 计数超上限 400 {@code EXPORT_TOO_LARGE}，全部在写出任何字节之前。
 */
@RestController
public class ExportController {

    private final DeviceExporter deviceExporter;
    private final AlarmExporter alarmExporter;
    private final ExportGate gate;
    private final OrganizationScopeResolver scopes;

    public ExportController(DeviceExporter deviceExporter, AlarmExporter alarmExporter, ExportGate gate,
                            OrganizationScopeResolver scopes) {
        this.deviceExporter = deviceExporter;
        this.alarmExporter = alarmExporter;
        this.gate = gate;
        this.scopes = scopes;
    }

    /** 设备导出：参数同 {@code GET /api/v1/devices}（不含分页）。 */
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
                        @RequestParam(required = false) String projectCode,
                        @RequestParam(required = false) String siteCode,
                        @RequestParam(required = false) String assetCode,
                        @RequestParam(required = false) Boolean includeDescendants,
                        @RequestParam(required = false) String sort,
                        @RequestParam(required = false) String tz,
                        HttpServletResponse response) {
        ZoneId zone = ExportSupport.zone(tz);
        DeviceFilter filter = DeviceFilter.parse(productKey, keyword, status, online, reported, createdFrom, createdTo,
                access);
        DeviceSort order = DeviceSort.parse(sort);
        OrganizationScope scope = scopes.resolve(projectCode, siteCode, assetCode, includeDescendants);
        try (ExportGate.Permit permit = gate.acquire()) {
            deviceExporter.export(filter, scope, order, zone, actor.username(), response);
        }
    }

    /** 告警导出：参数同 {@code GET /api/v1/alarms}（不含分页）。 */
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
}
