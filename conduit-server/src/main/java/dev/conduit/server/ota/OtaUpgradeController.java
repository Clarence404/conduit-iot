package dev.conduit.server.ota;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.ota.OtaDtos.IssueRequest;
import dev.conduit.server.ota.OtaDtos.UpgradeView;
import dev.conduit.server.web.PageView;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 单台固件升级 REST 接口（/api/v1/devices/{deviceKey}/ota-upgrades，V0.4-C spec 4.3）：
 * 发起与取消需要 device.command，查询需要 device.read（由 PermissionGateFilter 按路径段映射）；
 * 设备范围与租户过滤在 {@link OtaUpgradeService} 中经设备查询完成，范围外 404。
 */
@Tag(name = "设备")
@RestController
@RequestMapping("/api/v1/devices/{deviceKey}/ota-upgrades")
public class OtaUpgradeController {

    private final OtaUpgradeService service;

    public OtaUpgradeController(OtaUpgradeService service) {
        this.service = service;
    }

    /** 发起升级，返回 201 与 NOTIFIED 升级视图；错误码见 {@link OtaUpgradeService#issue}。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public UpgradeView issue(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String deviceKey,
                             @RequestBody IssueRequest request) {
        return service.issue(actor, deviceKey, request);
    }

    /** 分页列出设备的升级记录，按时间倒序。 */
    @GetMapping
    public PageView<UpgradeView> list(@PathVariable String deviceKey,
                                      @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                      @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(deviceKey, page, size);
    }

    /** 取消进行中的升级（令牌随之失效，不撤回设备上已在进行的安装）；已结束 409 UPGRADE_STATE_CONFLICT。 */
    @PostMapping("/{id}/cancel")
    public UpgradeView cancel(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String deviceKey,
                              @PathVariable String id) {
        return service.cancel(actor, deviceKey, id);
    }
}
