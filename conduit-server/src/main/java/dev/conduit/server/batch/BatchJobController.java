package dev.conduit.server.batch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchJobDtos.BatchItemView;
import dev.conduit.server.batch.BatchJobDtos.BatchJobView;
import dev.conduit.server.batch.BatchJobDtos.CreateBatchJobRequest;
import dev.conduit.server.batch.BatchJobDtos.PreviewRequest;
import dev.conduit.server.batch.BatchJobDtos.PreviewView;
import dev.conduit.server.web.PageView;
import io.swagger.v3.oas.annotations.tags.Tag;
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
 * 批量任务 REST 接口（/api/v1/batch-jobs，V0.4-A3 spec 6.1）。
 * <p>权限由 PermissionGateFilter 映射：GET 为 batch.read，其余（预览、创建、暂停、继续、取消）为 batch.manage；
 * 任务范围与圈选范围在 {@link BatchJobService} 中显式判断，enforce 下范围外 404。shadow 授权模式按旧路径矩阵：
 * 租户管理员可管理，只读用户只能 GET。
 * <p>创建与预览的请求体经 {@link BatchRequestReader} 严格读取：未知字段（含 {@code target} 内）400 {@code UNKNOWN_FIELD}，
 * 不会因拼错圈选字段而静默变成全租户圈选。
 */
@Tag(name = "批量任务")
@RestController
@Validated
@RequestMapping("/api/v1/batch-jobs")
public class BatchJobController {

    private final BatchJobService service;
    private final ObjectMapper json;

    public BatchJobController(BatchJobService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /** 创建并开始，返回 201 与 RUNNING 任务；错误码见 {@link BatchJobService#create}。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public BatchJobView create(@AuthenticationPrincipal AuthPrincipal actor,
                               @RequestBody JsonNode body) {
        return service.create(actor, BatchRequestReader.read(json, body, CreateBatchJobRequest.class));
    }

    /** 圈选预览：匹配台数与前 20 台。 */
    @PostMapping("/preview")
    public PreviewView preview(@RequestBody JsonNode body) {
        return service.preview(BatchRequestReader.read(json, body, PreviewRequest.class));
    }

    /** 分页列出可见任务，按创建倒序；state、type、productKey 可选。 */
    @GetMapping
    public PageView<BatchJobView> list(@RequestParam(required = false) String state,
                                       @RequestParam(required = false) String type,
                                       @RequestParam(required = false) String productKey,
                                       @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                       @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(state, type, productKey, page, size);
    }

    /** 任务详情与计数。 */
    @GetMapping("/{id}")
    public BatchJobView get(@PathVariable long id) {
        return service.get(id);
    }

    /** 设备明细，按执行顺序分页；state 可选。 */
    @GetMapping("/{id}/items")
    public PageView<BatchItemView> items(@PathVariable long id, @RequestParam(required = false) String state,
                                         @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                         @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.items(id, state, page, size);
    }

    /** 暂停（仅 RUNNING）。 */
    @PostMapping("/{id}/pause")
    public BatchJobView pause(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.pause(actor, id);
    }

    /** 继续（仅 PAUSED）。 */
    @PostMapping("/{id}/resume")
    public BatchJobView resume(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.resume(actor, id);
    }

    /** 取消（RUNNING / PAUSED）；已下发的不撤回。 */
    @PostMapping("/{id}/cancel")
    public BatchJobView cancel(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.cancel(actor, id);
    }
}
