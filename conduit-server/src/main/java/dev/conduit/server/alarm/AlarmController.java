package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.AlarmDtos.AckRequest;
import dev.conduit.server.alarm.AlarmDtos.AckResult;
import dev.conduit.server.alarm.AlarmDtos.AlarmDetail;
import dev.conduit.server.alarm.AlarmDtos.AlarmView;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.organization.OrganizationScopeResolver;
import dev.conduit.server.web.ApiException;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * 告警 REST 接口（/api/v1/alarms，V0.5-B spec 4、7、8）。权限由 PermissionGateFilter 映射：GET 为 alarm.read，
 * POST 为 alarm.ack；设备范围在 {@link AlarmService} 中判断，enforce 下详情范围外 404、确认中范围外的列入 skipped。
 * shadow 授权模式按旧路径矩阵：租户管理员可确认，只读用户只能 GET。
 */
@RestController
@Validated
@RequestMapping("/api/v1/alarms")
public class AlarmController {

    private final AlarmService service;
    private final OrganizationScopeResolver scopes;
    private final ObjectMapper json;

    public AlarmController(AlarmService service, OrganizationScopeResolver scopes, ObjectMapper json) {
        this.service = service;
        this.scopes = scopes;
        this.json = json;
    }

    /**
     * 分页列出可见告警，按开启时刻倒序。{@code state} 缺省 OPEN_OR_UNACKED（活跃与待确认），
     * 可选 ACTIVE / UNACKED / CLOSED / ALL；{@code from} / {@code to} 为开启时刻毫秒（左闭右开）。
     * <p>V0.6-A 组织范围：projectCode | siteCode | assetCode 至多一个（否则 400 INVALID_FILTER），按告警设备的当前归属过滤；
     * includeDescendants 缺省 true、只对 assetCode 有意义；编码不存在或不可见（按 alarm.read）400 ORGANIZATION_NOT_FOUND。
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
                                    @RequestParam(defaultValue = "1") @Min(1) int page,
                                    @RequestParam(defaultValue = "10") @Min(1) @Max(100) int size) {
        return service.list(actor, state, severity, type, productKey, deviceKey, from, to,
                scopes.resolve(projectCode, siteCode, assetCode, includeDescendants), page, size);
    }

    /** 告警详情（含时间线、通知记录）。 */
    @GetMapping("/{id}")
    public AlarmDetail get(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        return service.get(actor, id);
    }

    /** 批量确认（≤ 100 条）；请求体严格读取，未声明的字段 400 UNKNOWN_FIELD。 */
    @PostMapping("/ack")
    public AckResult ack(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        AckRequest request = BatchRequestReader.read(json, body, AckRequest.class);
        if (request == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "请求体不能为空", "INVALID_REQUEST");
        }
        return service.ack(actor, request);
    }
}
