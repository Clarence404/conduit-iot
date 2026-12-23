package dev.conduit.server.apikey;

import dev.conduit.server.apikey.ApiCallDtos.CallView;
import dev.conduit.server.apikey.ApiKeyDtos.KeyPage;
import dev.conduit.server.apikey.ApiKeyDtos.KeyView;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.web.PageView;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 本租户全部 API 密钥（/api/v1/api-keys，V0.7-A spec 9.2）：查看与吊销，没有创建入口（创建永远是本人）。
 * <p>权限：enforce 下由 PermissionGateFilter 要求租户级持有 apikey.manage（单个密钥越权 404、集合 403）；
 * shadow 下 SecurityConfig 只放行租户管理员（含 GET）。代入的平台管理员按权限照常可用（吊销泄露密钥是合理的支持操作）。
 */
@RestController
@Validated
@RequestMapping("/api/v1/api-keys")
public class TenantApiKeyController {

    private final ApiKeyService service;

    public TenantApiKeyController(ApiKeyService service) {
        this.service = service;
    }

    /** 分页列出本租户密钥，可按名称 / keyId、状态、所属用户名筛选；视图带所属用户。 */
    @GetMapping
    public KeyPage list(@RequestParam(required = false) String keyword,
                        @RequestParam(required = false) String status,
                        @RequestParam(required = false) String username,
                        @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                        @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.listTenant(keyword, status, username, page, size);
    }

    /** 吊销本租户任一把未吊销的密钥，返回视图。 */
    @PostMapping("/{id}/revoke")
    public KeyView revoke(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.revokeAny(actor, id);
    }

    /** 本租户任一密钥的调用记录，按时间倒序，缺省每页 20 条；{@code status} = 2xx / 4xx / 5xx。 */
    @GetMapping("/{id}/calls")
    public PageView<CallView> calls(@PathVariable long id,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                    @RequestParam(defaultValue = "20") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.calls(service.requireInTenant(id), status, page, size);
    }
}
