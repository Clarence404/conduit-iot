package dev.conduit.server.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.web.PageView;
import dev.conduit.server.webhook.WebhookDtos.DeliveryDetail;
import dev.conduit.server.webhook.WebhookDtos.DeliveryView;
import dev.conduit.server.webhook.WebhookDtos.ResendResult;
import dev.conduit.server.webhook.WebhookDtos.SaveRequest;
import dev.conduit.server.webhook.WebhookDtos.SecretView;
import dev.conduit.server.webhook.WebhookDtos.TestResult;
import dev.conduit.server.webhook.WebhookDtos.WebhookView;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 数据推送接口（/api/v1/webhooks，V0.7-B）。读写都要求租户级 push.manage；shadow 下只给租户管理员（含进入租户的平台管理员）。
 * 不在 API 密钥的开放清单里：泄露的密钥不能把数据改发到别处。请求体严格读取。
 */
@RestController
@Validated
@RequestMapping("/api/v1/webhooks")
public class WebhookController {

    private final WebhookService service;
    private final ObjectMapper json;

    public WebhookController(WebhookService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /** 全部推送（每租户最多 10 个，不分页）。 */
    @GetMapping
    public List<WebhookView> list() {
        return service.list();
    }

    /** 新建，201；签名密钥只在这里出现一次。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public SecretView create(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return service.create(actor, BatchRequestReader.read(json, body, SaveRequest.class));
    }

    /** 详情。 */
    @GetMapping("/{id}")
    public WebhookView get(@PathVariable long id) {
        return service.get(id);
    }

    /** 修改（整体替换，带 expectedVersion）。 */
    @PutMapping("/{id}")
    public WebhookView update(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id, @RequestBody JsonNode body) {
        return service.update(actor, id, BatchRequestReader.read(json, body, SaveRequest.class));
    }

    /** 删除（连同推送记录），204。 */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        service.delete(actor, id);
    }

    /** 启用。 */
    @PostMapping("/{id}/enable")
    public WebhookView enable(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.enable(actor, id);
    }

    /** 停用，未发的记为已放弃。 */
    @PostMapping("/{id}/disable")
    public WebhookView disable(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.disable(actor, id);
    }

    /** 重新生成签名密钥，旧密钥 24 小时内继续有效。 */
    @PostMapping("/{id}/rotate-secret")
    public SecretView rotateSecret(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.rotateSecret(actor, id);
    }

    /** 当场发送一条测试消息。 */
    @PostMapping("/{id}/test")
    public TestResult test(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.test(actor, id);
    }

    /** 推送记录分页。 */
    @GetMapping("/{id}/deliveries")
    public PageView<DeliveryView> deliveries(@PathVariable long id, @RequestParam(required = false) String status,
                                             @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                             @RequestParam(defaultValue = "20") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.deliveries(id, status, page, size);
    }

    /** 单条记录与发出的报文。 */
    @GetMapping("/{id}/deliveries/{deliveryId}")
    public DeliveryDetail delivery(@PathVariable long id, @PathVariable long deliveryId) {
        return service.delivery(id, deliveryId);
    }

    /** 重新发送一条。 */
    @PostMapping("/{id}/deliveries/{deliveryId}/resend")
    public DeliveryView resend(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id, @PathVariable long deliveryId) {
        return service.resend(actor, id, deliveryId);
    }

    /** 重新发送全部失败的。 */
    @PostMapping("/{id}/deliveries/resend-failed")
    public ResendResult resendFailed(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.resendFailed(actor, id);
    }
}
