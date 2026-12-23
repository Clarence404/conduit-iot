package dev.conduit.server.device;

import dev.conduit.server.device.DeviceStats.DeviceStatsView;
import dev.conduit.server.organization.OrganizationScopeResolver;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 范围设备统计接口 {@code GET /api/v1/device-stats}（V0.6-A spec 4.2），供资产工作台概览卡与仪表盘使用。
 * 路径不放在 {@code /devices/} 下：{@code stats} 是合法的自定义 deviceKey，{@code GET /devices/stats} 会与设备详情冲突。
 * 网关登记 {@code device.read}；设备由拦截器按调用者范围过滤。
 */
@Tag(name = "设备统计")
@RestController
public class DeviceStatsController {

    private final DeviceStats stats;
    private final OrganizationScopeResolver scopes;

    public DeviceStatsController(DeviceStats stats, OrganizationScopeResolver scopes) {
        this.stats = stats;
        this.scopes = scopes;
    }

    /**
     * 统计调用者可见的设备：总数、启用、停用、退役、在线、离线（在线只算启用设备，Redis 不可用时在线 / 离线为 null）。
     * projectCode | siteCode | assetCode 至多一个（否则 400 INVALID_FILTER），都不给为可见的全租户；includeDescendants 缺省 true、
     * 只对 assetCode 有意义；编码不存在或不可见 400 ORGANIZATION_NOT_FOUND；范围超过上限 400 SCOPE_TOO_LARGE。
     */
    @GetMapping("/api/v1/device-stats")
    public DeviceStatsView stats(@RequestParam(required = false) String projectCode,
                                 @RequestParam(required = false) String siteCode,
                                 @RequestParam(required = false) String assetCode,
                                 @RequestParam(required = false) Boolean includeDescendants) {
        return stats.scope(scopes.resolve(projectCode, siteCode, assetCode, includeDescendants));
    }
}
