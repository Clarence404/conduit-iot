package dev.conduit.server.shadow;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.shadow.ShadowDtos.PatchDesiredRequest;
import dev.conduit.server.shadow.ShadowDtos.ShadowView;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设备影子 REST 接口（/api/v1/devices/{deviceKey}/shadow）：读需要 device.read，修改期望值与重新下发需要 device.command
 * （由 PermissionGateFilter 映射；shadow 授权模式按旧路径矩阵：租户成员可读，仅租户管理员可写）。
 * 设备范围与租户过滤、读最新值权限在 {@link ShadowService} 中完成。
 */
@Tag(name = "设备")
@RestController
@RequestMapping("/api/v1/devices/{deviceKey}/shadow")
public class ShadowController {

    private final ShadowService service;

    public ShadowController(ShadowService service) {
        this.service = service;
    }

    /** 读设备影子；无影子时返回 version 0 的空影子。 */
    @GetMapping
    public ShadowView get(@PathVariable String deviceKey) {
        return service.view(deviceKey);
    }

    /** 修改期望值，返回新影子与下发结果；错误码见 {@link ShadowService#patchDesired}。 */
    @PatchMapping("/desired")
    public ShadowView patch(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String deviceKey,
                            @RequestBody PatchDesiredRequest request) {
        return service.patchDesired(actor, deviceKey, request);
    }

    /** 期望值内容不变、版本 +1 并重新下发；无期望值 409 SHADOW_EMPTY。 */
    @PostMapping("/resync")
    public ShadowView resync(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String deviceKey) {
        return service.resync(actor, deviceKey);
    }
}
