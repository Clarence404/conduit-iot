package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.AlarmDtos.AckRequest;
import dev.conduit.server.alarm.AlarmDtos.AckResult;
import dev.conduit.server.alarm.AlarmDtos.AlarmDetail;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.alarm.AlarmDtos.AssignRequest;
import dev.conduit.server.alarm.AlarmDtos.CountView;
import dev.conduit.server.alarm.AlarmDtos.CommentRequest;
import dev.conduit.server.alarm.AlarmDtos.EventView;
import dev.conduit.server.alarm.AlarmDtos.HandleRequest;
import dev.conduit.server.alarm.AlarmDtos.HandleResult;
import dev.conduit.server.alarm.AlarmDtos.UserRef;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.organization.OrganizationScopeResolver;
import dev.conduit.server.web.ApiException;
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

import java.util.List;

/**
 * 告警 REST 接口（/api/v1/alarms，V0.5-B spec 4、7、8）。权限由 PermissionGateFilter 映射：GET 为 alarm.read，
 * POST 为 alarm.ack；设备范围在 {@link AlarmService} 中判断，enforce 下详情范围外 404、确认中范围外的列入 skipped。
 * shadow 授权模式按旧路径矩阵：租户管理员可确认，只读用户只能 GET。
 * <p>V0.6-B：评论、手工关闭、重新打开（{@link AlarmWorkflowService}）与确认同为 alarm.ack；评论是单条告警的子资源，
 * enforce 下范围外 404，关闭与重新打开是集合入口，范围外逐条跳过。请求体一律严格读取。
 * <p>V0.6-B 指派：{@code POST /assign} 与确认同为集合入口（alarm.ack）；单条告警候选人 {@code GET /{id}/assignees} 权限码
 * alarm.ack 且网关按写请求处理（只读模式拒绝，范围外 404）；租户级候选人 {@code GET /assignees} 与我的待处理计数
 * {@code GET /mine/count} 为 alarm.read。
 */
@Tag(name = "告警")
@RestController
@Validated
@RequestMapping("/api/v1/alarms")
public class AlarmController {

    private final AlarmService service;
    private final AlarmWorkflowService workflow;
    private final AlarmAssigneeService assignees;
    private final OrganizationScopeResolver scopes;
    private final ObjectMapper json;

    public AlarmController(AlarmService service, AlarmWorkflowService workflow, AlarmAssigneeService assignees,
                           OrganizationScopeResolver scopes, ObjectMapper json) {
        this.service = service;
        this.workflow = workflow;
        this.assignees = assignees;
        this.scopes = scopes;
        this.json = json;
    }

    /**
     * 分页列出可见告警，按开启时刻倒序。{@code state} 缺省 OPEN_OR_UNACKED（活跃与待确认），
     * 可选 ACTIVE / UNACKED / CLOSED / ALL；{@code from} / {@code to} 为开启时刻毫秒（左闭右开）。
     * <p>V0.6-A 组织范围：projectCode | siteCode | assetCode 至多一个（否则 400 INVALID_FILTER），按告警设备的当前归属过滤；
     * includeDescendants 缺省 true、只对 assetCode 有意义；编码不存在或不可见（按 alarm.read）400 ORGANIZATION_NOT_FOUND。
     * <p>V0.6-B {@code assignee}：{@code me} / {@code none} / 本租户用户名（不存在返回空页）。
     */
    @GetMapping
    public PageView<AlarmView> list(@AuthenticationPrincipal AuthPrincipal actor,
                                    @RequestParam(required = false) String state,
                                    @RequestParam(required = false) String severity,
                                    @RequestParam(required = false) String type,
                                    @RequestParam(required = false) String productKey,
                                    @RequestParam(required = false) String deviceKey,
                                    @RequestParam(required = false) Long from,
                                    @RequestParam(required = false) Long to,
                                    @RequestParam(required = false) String projectCode,
                                    @RequestParam(required = false) String siteCode,
                                    @RequestParam(required = false) String assetCode,
                                    @RequestParam(required = false) Boolean includeDescendants,
                                    @RequestParam(required = false) String assignee,
                                    @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                    @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(actor, state, severity, type, productKey, deviceKey, from, to,
                scopes.resolve(projectCode, siteCode, assetCode, includeDescendants), assignee, page, size);
    }

    /** 告警详情（含时间线、通知记录）。 */
    @GetMapping("/{id}")
    public AlarmDetail get(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.get(actor, id);
    }

    /** 批量确认（≤ 100 条）；请求体严格读取，未声明的字段 400 UNKNOWN_FIELD。 */
    @PostMapping("/ack")
    public AckResult ack(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return service.ack(actor, read(body, AckRequest.class));
    }

    /** 评论（V0.6-B）：正文 1～1000 个字符，每条告警最多 500 条；返回 201 与新写入的时间线事件。 */
    @PostMapping("/{id}/comments")
    @ResponseStatus(HttpStatus.CREATED)
    public EventView comment(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id,
                             @RequestBody JsonNode body) {
        return workflow.comment(actor, id, read(body, CommentRequest.class));
    }

    /** 批量手工关闭（V0.6-B，≤ 100 条，备注必填）；不写通知。 */
    @PostMapping("/close")
    public HandleResult close(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return workflow.close(actor, read(body, HandleRequest.class));
    }

    /** 批量重新打开已关闭的告警（V0.6-B，≤ 100 条，备注必填）；回到待确认，指派保留。 */
    @PostMapping("/reopen")
    public HandleResult reopen(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return workflow.reopen(actor, read(body, HandleRequest.class));
    }

    /** 批量指派（V0.6-B，≤ 100 条）：{@code assignee} 为本租户用户名，null 取消指派；备注可选。 */
    @PostMapping("/assign")
    public HandleResult assign(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return workflow.assign(actor, read(body, AssignRequest.class));
    }

    /** 单条告警的候选被指派人（V0.6-B）：对告警设备有 alarm.read 的本租户启用用户，最多 50 个；告警范围外 404。 */
    @GetMapping("/{id}/assignees")
    public List<UserRef> assigneesForAlarm(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id,
                                           @RequestParam(required = false) String keyword) {
        return assignees.forAlarm(actor, id, keyword);
    }

    /** 租户级候选人（V0.6-B，告警中心「指派给」筛选）：只列与调用者共享 alarm.read 位置的用户，最多 50 个。 */
    @GetMapping("/assignees")
    public List<UserRef> assigneesForTenant(@AuthenticationPrincipal AuthPrincipal actor,
                                            @RequestParam(required = false) String keyword) {
        return assignees.forTenant(actor, keyword);
    }

    /**
     * 我的待处理（V0.6-B）：指派给调用者且未关闭的告警数。与列表 {@code state=OPEN_OR_UNACKED&assignee=me} 同一筛选
     * （同一 {@link AlarmService#prepare} 与查询条件），两者不会不一致；只计数，不组装视图（每个在线用户每 60 秒一次）。
     */
    @GetMapping("/mine/count")
    public CountView mineCount(@AuthenticationPrincipal AuthPrincipal actor) {
        return new CountView(service.count(
                service.prepare(actor, "OPEN_OR_UNACKED", (String) null, null, null, null, null, null, null, "me")));
    }

    /** 严格读取请求体（未声明的字段 400 UNKNOWN_FIELD）；请求体为 JSON null 时 400 INVALID_REQUEST。 */
    private <T extends Record> T read(JsonNode body, Class<T> type) {
        T request = BatchRequestReader.read(json, body, type);
        if (request == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty");
        }
        return request;
    }
}
