package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.AlarmRuleDtos.RuleView;
import dev.conduit.server.alarm.AlarmRuleDtos.SaveRuleRequest;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.web.ApiException;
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

/**
 * 告警规则 REST 接口（/api/v1/alarm-rules，V0.5-B spec 3、8）。权限由 PermissionGateFilter 映射：GET 为 alarm.read，
 * 其余为 rule.manage；规则范围在 {@link AlarmRuleService} 中显式判断，enforce 下范围外 404。shadow 授权模式按旧路径矩阵：
 * 租户管理员可管理，只读用户只能 GET。创建与修改的请求体经 {@link BatchRequestReader} 严格读取：未知字段 400 UNKNOWN_FIELD，
 * 不会因拼错范围字段而静默变成全产品规则。
 */
@Tag(name = "告警规则")
@RestController
@Validated
@RequestMapping("/api/v1/alarm-rules")
public class AlarmRuleController {

    private final AlarmRuleService service;
    private final ObjectMapper json;

    public AlarmRuleController(AlarmRuleService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /** 分页列出可见规则，按 id 倒序；productKey、type 可选。 */
    @GetMapping
    public PageView<RuleView> list(@RequestParam(required = false) String productKey,
                                   @RequestParam(required = false) String type,
                                   @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                   @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(productKey, type, page, size);
    }

    /** 创建规则，返回 201 与视图；错误码见 {@link AlarmRuleService}。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RuleView create(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return service.create(actor, read(body));
    }

    /** 规则详情。 */
    @GetMapping("/{id}")
    public RuleView get(@PathVariable long id) {
        return service.get(id);
    }

    /** 全量修改，版本加一。 */
    @PutMapping("/{id}")
    public RuleView update(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id,
                           @RequestBody JsonNode body) {
        return service.update(actor, id, read(body));
    }

    /** 启用。 */
    @PostMapping("/{id}/enable")
    public RuleView enable(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.setEnabled(actor, id, true);
    }

    /** 停用。 */
    @PostMapping("/{id}/disable")
    public RuleView disable(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.setEnabled(actor, id, false);
    }

    /** 删除规则（已有告警保留）。 */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        service.delete(actor, id);
    }

    private SaveRuleRequest read(JsonNode body) {
        SaveRuleRequest request = BatchRequestReader.read(json, body, SaveRuleRequest.class);
        if (request == null) {
            throw ApiException.badRequest("INVALID_REQUEST", "bodyEmpty");
        }
        return request;
    }
}
