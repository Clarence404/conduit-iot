package dev.conduit.server.dashboard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.dashboard.DashboardDtos.CopyDashboardRequest;
import dev.conduit.server.dashboard.DashboardDtos.CreateDashboardRequest;
import dev.conduit.server.dashboard.DashboardDtos.DashboardView;
import dev.conduit.server.dashboard.DashboardDtos.UpdateDashboardRequest;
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
 * 仪表盘 REST 接口（/api/v1/dashboards，V0.6-A spec 5.4）。
 * <p>权限由 PermissionGateFilter 映射：GET 为 dashboard.read，其余为 dashboard.manage；单个仪表盘越权统一 404。
 * 仪表盘范围在 {@link DashboardService} 中显式判断。shadow 授权模式按旧路径矩阵：租户管理员可管理，只读用户只能 GET。
 * <p>请求体经 {@link DashboardRequestReader} 严格读取：顶层与 {@code scope} 内的未知字段 400 {@code UNKNOWN_FIELD}。
 */
@Tag(name = "仪表盘")
@RestController
@Validated
@RequestMapping("/api/v1/dashboards")
public class DashboardController {

    private final DashboardService service;
    private final ObjectMapper json;

    public DashboardController(DashboardService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    /** 分页列出可见的仪表盘（不含布局），按更新时间倒序；keyword 按名称模糊匹配。 */
    @GetMapping
    public PageView<DashboardView> list(@RequestParam(required = false) String keyword,
                                        @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                        @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        return service.list(keyword, page, size);
    }

    /** 创建，201；layout 缺省为空板。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public DashboardView create(@AuthenticationPrincipal AuthPrincipal actor, @RequestBody JsonNode body) {
        return service.create(actor, DashboardRequestReader.read(json, body, CreateDashboardRequest.class));
    }

    /** 详情（含布局与版本）。 */
    @GetMapping("/{id}")
    public DashboardView get(@PathVariable long id) {
        return service.get(id);
    }

    /** 修改（带 expectedVersion），返回生效后的视图。 */
    @PutMapping("/{id}")
    public DashboardView update(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id,
                                @RequestBody JsonNode body) {
        return service.update(actor, id, DashboardRequestReader.read(json, body, UpdateDashboardRequest.class));
    }

    /** 删除，204。 */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id) {
        service.delete(actor, id);
    }

    /** 复制，201；请求体可省略，{@code name} 缺省「原名 副本」。 */
    @PostMapping("/{id}/copy")
    @ResponseStatus(HttpStatus.CREATED)
    public DashboardView copy(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable long id,
                              @RequestBody(required = false) JsonNode body) {
        return service.copy(actor, id, DashboardRequestReader.read(json, body, CopyDashboardRequest.class));
    }
}
