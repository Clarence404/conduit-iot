package dev.conduit.server.credential;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.credential.CredentialDtos.RotationView;
import dev.conduit.server.web.PageView;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 在线轮换密钥 REST 接口（/api/v1/devices/{deviceKey}/credential-rotations，V0.4-B spec 4.5）：
 * 发起与取消需要 device.secret.rotate，查询需要 device.read（由 PermissionGateFilter 按路径段映射）；
 * 设备范围与租户过滤在 {@link CredentialRotationService} 中经设备查询完成，范围外 404。
 */
@Tag(name = "设备")
@RestController
@RequestMapping("/api/v1/devices/{deviceKey}/credential-rotations")
public class CredentialRotationController {

    private final CredentialRotationService service;

    public CredentialRotationController(CredentialRotationService service) {
        this.service = service;
    }

    /** 发起在线轮换，返回 201 与 PENDING 轮换视图；错误码见 {@link CredentialRotationService#issue}。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RotationView issue(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String deviceKey) {
        return service.issue(actor, deviceKey);
    }

    /** 分页列出设备的轮换记录，按时间倒序。 */
    @GetMapping
    public PageView<RotationView> list(@PathVariable String deviceKey,
                                       @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                       @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(deviceKey, page, size);
    }

    /** 取消进行中的轮换；已结束 409 ROTATION_STATE_CONFLICT。 */
    @PostMapping("/{id}/cancel")
    public RotationView cancel(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String deviceKey,
                               @PathVariable String id) {
        return service.cancel(actor, deviceKey, id);
    }
}
