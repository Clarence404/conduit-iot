package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.report.ReportDtos.CreateReportRequest;
import dev.conduit.server.report.ReportDtos.RecipientCandidate;
import dev.conduit.server.report.ReportDtos.RunPage;
import dev.conduit.server.report.ReportDtos.RunView;
import dev.conduit.server.report.ReportDtos.ScheduleView;
import dev.conduit.server.report.ReportDtos.UpdateReportRequest;
import dev.conduit.server.web.PageView;
import io.swagger.v3.oas.annotations.tags.Tag;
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
 * 报表计划 REST 接口（/api/v1/report-schedules，V0.6-C spec 9.1、9.2）。
 * <p>权限由 PermissionGateFilter 映射：GET 为 report.read，其余为 report.manage；单个计划（{@code /{id}…}）越权统一 404，
 * 列表与创建是集合入口 403；收件人候选 {@code GET /recipients} 按写请求处理（report.manage，只读模式 403）。
 * 计划范围与类型的数据权限在 {@link ReportScheduleService} 中显式判断。shadow 授权模式按旧路径矩阵：租户管理员可管理，
 * 只读用户可看列表、详情与运行记录。
 * <p>请求体经 {@link ReportRequestReader} 严格读取：顶层、{@code scope} 与 {@code params}（按类型）的未知字段 400
 * {@code UNKNOWN_FIELD}。
 */
@Tag(name = "报表计划")
@RestController
@Validated
@RequestMapping("/api/v1/report-schedules")
public class ReportScheduleController {

    private final ReportScheduleService service;
    private final ObjectMapper json;

    public ReportScheduleController(ReportScheduleService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /** 分页列出可见的计划，按更新时间倒序；可按名称、类型、启用状态筛选。 */
    @GetMapping
    public PageView<ScheduleView> list(@RequestParam(required = false) String keyword,
                                       @RequestParam(required = false) String type,
                                       @RequestParam(required = false) Boolean enabled,
                                       @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                       @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(keyword, type, enabled, page, size);
    }

    /** 创建，201。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ScheduleView create(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return service.create(actor, ReportRequestReader.read(json, body, CreateReportRequest.class));
    }

    /** 收件人候选：在该范围上持有该类型数据权限的本租户启用用户（最多 50 个）。 */
    @GetMapping("/recipients")
    public List<RecipientCandidate> recipients(@RequestParam String type,
                                               @RequestParam(required = false) String scopeType,
                                               @RequestParam(required = false) String scopeCode,
                                               @RequestParam(required = false) String keyword) {
        return service.recipients(type, scopeType, scopeCode, keyword);
    }

    /** 详情。 */
    @GetMapping("/{id}")
    public ScheduleView get(@PathVariable long id) {
        return service.get(id);
    }

    /** 修改（整体替换，带 expectedVersion），返回生效后的视图。 */
    @PutMapping("/{id}")
    public ScheduleView update(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id,
                               @RequestBody JsonNode body) {
        return service.update(actor, id, ReportRequestReader.read(json, body, UpdateReportRequest.class));
    }

    /** 删除（级联删除运行记录与文件），204。 */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        service.delete(actor, id);
    }

    /** 启用（负责人改为操作人），返回视图。 */
    @PostMapping("/{id}/enable")
    public ScheduleView enable(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.enable(actor, id);
    }

    /** 停用，返回视图。 */
    @PostMapping("/{id}/disable")
    public ScheduleView disable(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.disable(actor, id);
    }

    /** 立即运行，202，返回运行视图。 */
    @PostMapping("/{id}/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public RunView run(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.runNow(actor, id);
    }

    /** 运行记录分页（按创建时刻倒序），顶层带 channelConfigured。 */
    @GetMapping("/{id}/runs")
    public RunPage runs(@PathVariable long id, @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                        @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.runs(id, page, size);
    }
}
