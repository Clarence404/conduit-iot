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
 * 平台密钥管理（/api/v1/platform/api-keys，spec 第 6 节）：只接受平台管理员的登录令牌——路径矩阵限定平台管理员角色，
 * 平台密钥自身被 {@link PlatformApiCatalog} 挡在外面。
 */
@RestController
@Validated
@RequestMapping("/api/v1/platform/api-keys")
public class PlatformApiKeyController {

    private final PlatformApiKeyService service;

    public PlatformApiKeyController(PlatformApiKeyService service) {
        this.service = service;
    }

    /** 分页列出全部平台密钥，可按名称 / keyId 与状态筛选。 */
    @GetMapping
    public KeyPage list(@RequestParam(required = false) String keyword,
                        @RequestParam(required = false) String status,
                        @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                        @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(keyword, status, page, size);
    }

    /** 创建平台密钥；完整文本只在这次响应中出现。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CreatedView create(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody(required = false) JsonNode body) {
        return service.create(actor, body);
    }

    /** 吊销任一把未吊销的平台密钥。 */
    @PostMapping("/{id}/revoke")
    public KeyView revoke(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.revoke(actor, id);
    }

    /** 调用记录，按时间倒序，缺省每页 20 条；{@code status} = 2xx / 4xx / 5xx。 */
    @GetMapping("/{id}/calls")
    public PageView<CallView> calls(@PathVariable long id,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                    @RequestParam(defaultValue = "20") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.calls(id, status, page, size);
    }
}
