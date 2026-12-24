package dev.conduit.server.command;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.command.CommandDtos.CommandView;
import dev.conduit.server.command.CommandDtos.IssueCommandRequest;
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
 * 设备指令 REST 接口（/api/v1/devices/{deviceKey}/commands）：下发需要 device.command，查询需要 device.read
 * （由 PermissionGateFilter 映射）；设备范围与租户过滤在 {@link CommandService} 中经设备查询完成。
 */
@Tag(name = "设备")
@RestController
@RequestMapping("/api/v1/devices/{deviceKey}/commands")
public class DeviceCommandController {

    private final CommandService service;

    public DeviceCommandController(CommandService service) {
        this.service = service;
    }

    /** 下发指令，返回 202 与 PENDING 记录；错误码见 {@link CommandService#issue}。 */
    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public CommandView issue(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String deviceKey,
                             @RequestBody IssueCommandRequest request) {
        return service.issue(actor, deviceKey, request);
    }

    /** 分页列出设备的指令，按时间倒序；status 可选。 */
    @GetMapping
    public PageView<CommandView> list(@PathVariable String deviceKey,
                                      @RequestParam(required = false) String status,
                                      @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                      @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(deviceKey, status, page, size);
    }

    /** 取设备的一条指令；不属于该设备时 404。 */
    @GetMapping("/{id}")
    public CommandView get(@PathVariable String deviceKey, @PathVariable String id) {
        return service.get(deviceKey, id);
    }
}
