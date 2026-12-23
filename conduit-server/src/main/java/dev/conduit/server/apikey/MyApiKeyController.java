package dev.conduit.server.apikey;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.apikey.ApiCallDtos.CallView;
import dev.conduit.server.apikey.ApiKeyDtos.CreatedView;
import dev.conduit.server.apikey.ApiKeyDtos.KeyPage;
import dev.conduit.server.apikey.ApiKeyDtos.KeyView;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.web.PageView;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 自己的 API 密钥（/api/v1/me/api-keys，V0.7-A spec 9.1）：任何租户用户都可为自己创建、查看、吊销，不需要额外权限点
 * （密钥权限天然不超过本人）；平台管理员与代入身份一律 403 {@code API_KEY_NOT_ALLOWED}（在服务内判断）。
 * 路径在 /api/v1/me/** 下，权限网关不介入；不开放给密钥调用（开放清单不含 me）。
 */
@RestController
@Validated
@RequestMapping("/api/v1/me/api-keys")
public class MyApiKeyController {

    private final ApiKeyService service;

    public MyApiKeyController(ApiKeyService service) {
        this.service = service;
    }

    /** 本人的全部密钥（含已吊销），按创建时间倒序，缺省每页 10 条。 */
    @GetMapping
    public KeyPage list(@AuthenticationPrincipal AuthPrincipal actor,
                        @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                        @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.listMine(actor, page, size);
    }

    /** 创建，201；响应中的 token 只出现这一次。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedView create(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody(required = false) JsonNode body) {
        return service.create(actor, body);
    }

    /** 吊销本人的密钥，返回视图。 */
    @PostMapping("/{id}/revoke")
    public KeyView revoke(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.revokeMine(actor, id);
    }

    /** 本人密钥的调用记录，按时间倒序，缺省每页 20 条；{@code status} = 2xx / 4xx / 5xx。 */
    @GetMapping("/{id}/calls")
    public PageView<CallView> calls(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                    @RequestParam(defaultValue = "20") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.calls(service.requireMine(actor, id), status, page, size);
    }
}
