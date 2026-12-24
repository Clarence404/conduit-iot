package dev.conduit.server.device.gateway;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.device.DeviceDtos.DeviceView;
import dev.conduit.server.device.gateway.GatewayDtos.BindResult;
import dev.conduit.server.device.gateway.GatewayDtos.SubDevicesRequest;
import dev.conduit.server.device.gateway.GatewayDtos.UnbindResult;
import dev.conduit.server.web.PageView;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 网关子设备接口（V0.4-D，/api/v1/devices/{gatewayKey}/sub-devices）：列表需要 device.read，绑定与解绑需要 device.manage
 * （路径登记见 PermissionGateFilter）。每次绑定 / 解绑请求记一行 INFO（网关、台数、操作人），不记请求体。业务逻辑在 {@link GatewayBindingService}。
 */
@Tag(name = "设备")
@RestController
@RequestMapping("/api/v1/devices/{gatewayKey}/sub-devices")
public class GatewayBindingController {

    private static final Logger log = LoggerFactory.getLogger(GatewayBindingController.class);

    private final GatewayBindingService service;

    public GatewayBindingController(GatewayBindingService service) {
        this.service = service;
    }

    /** 分页列出网关的子设备。 */
    @GetMapping
    public PageView<DeviceView> list(@PathVariable String gatewayKey,
                                     @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                     @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.children(gatewayKey, page, size);
    }

    /** 绑定一批子设备到网关。 */
    @PostMapping
    public BindResult bind(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                           @Valid @RequestBody SubDevicesRequest request) {
        BindResult result = service.bind(gatewayKey, request.deviceKeys());
        log.info("Sub-devices bound: gateway={}, count={}, operator={}", gatewayKey, result.bound(),
                actor == null ? null : actor.username());
        return result;
    }

    /** 从网关解绑一批子设备。 */
    @PostMapping("/unbind")
    public UnbindResult unbind(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String gatewayKey,
                               @Valid @RequestBody SubDevicesRequest request) {
        UnbindResult result = service.unbind(gatewayKey, request.deviceKeys());
        log.info("Sub-devices unbound: gateway={}, count={}, operator={}", gatewayKey, result.unbound(),
                actor == null ? null : actor.username());
        return result;
    }
}
