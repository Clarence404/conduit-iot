package dev.conduit.server.forward;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.forward.ForwardDtos.BatchDetail;
import dev.conduit.server.forward.ForwardDtos.BatchView;
import dev.conduit.server.forward.ForwardDtos.ForwardView;
import dev.conduit.server.forward.ForwardDtos.HourView;
import dev.conduit.server.forward.ForwardDtos.ResendResult;
import dev.conduit.server.forward.ForwardDtos.SaveRequest;
import dev.conduit.server.forward.ForwardDtos.SecretView;
import dev.conduit.server.web.PageView;
import dev.conduit.server.webhook.WebhookDtos.TestResult;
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
 * 数据转发接口（/api/v1/data-forwards，V0.7-B 第二批）。权限同事件推送：读写都要求租户级 push.manage，不在 API 密钥的开放清单里。
 * 请求体严格读取。
 */
@RestController
@Validated
@RequestMapping("/api/v1/data-forwards")
public class ForwardController {

    private final ForwardService service;
    private final ObjectMapper json;

    public ForwardController(ForwardService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /** 全部转发（每租户最多 5 个，不分页）。 */
    @GetMapping
    public List<ForwardView> list() {
        return service.list();
    }

    /** 新建，201；HTTP 的签名密钥只在这里出现一次。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public SecretView create(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return service.create(actor, BatchRequestReader.read(json, body, SaveRequest.class));
    }

    /** 详情。 */
    @GetMapping("/{id}")
    public ForwardView get(@PathVariable long id) {
        return service.get(id);
    }

    /** 修改（整体替换，带 expectedVersion）。 */
    @PutMapping("/{id}")
    public ForwardView update(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id, @RequestBody JsonNode body) {
        return service.update(actor, id, BatchRequestReader.read(json, body, SaveRequest.class));
    }

    /** 删除（连同积压与记录），204。 */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        service.delete(actor, id);
    }

    /** 启用，从新数据开始。 */
    @PostMapping("/{id}/enable")
    public ForwardView enable(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.toggle(actor, id, true);
    }

    /** 停用并清空积压。 */
    @PostMapping("/{id}/disable")
    public ForwardView disable(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.toggle(actor, id, false);
    }

    /** 重新生成签名密钥（只有 HTTP），旧密钥 24 小时内继续有效。 */
    @PostMapping("/{id}/rotate-secret")
    public SecretView rotateSecret(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.rotateSecret(actor, id);
    }

    /** 当场发送一条测试数据。 */
    @PostMapping("/{id}/test")
    public TestResult test(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.test(actor, id);
    }

    /** 近 30 天每小时的送达与失败条数。 */
    @GetMapping("/{id}/stats")
    public List<HourView> stats(@PathVariable long id) {
        return service.stats(id);
    }

    /** 转发记录分页。 */
    @GetMapping("/{id}/batches")
    public PageView<BatchView> batches(@PathVariable long id, @RequestParam(required = false) String status,
                                       @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                       @RequestParam(defaultValue = "20") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.batches(id, status, page, size);
    }

    /** 单批记录与数据。 */
    @GetMapping("/{id}/batches/{batchId}")
    public BatchDetail batch(@PathVariable long id, @PathVariable long batchId) {
        return service.batch(id, batchId);
    }

    /** 重新发送一批失败的。 */
    @PostMapping("/{id}/batches/{batchId}/resend")
    public BatchView resend(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id, @PathVariable long batchId) {
        return service.resend(actor, id, batchId);
    }

    /** 重新发送全部失败且数据还在的。 */
    @PostMapping("/{id}/batches/resend-failed")
    public ResendResult resendFailed(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.resendFailed(actor, id);
    }
}
