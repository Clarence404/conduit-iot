package dev.conduit.server.device;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.batch.BatchRequestReader;
import dev.conduit.server.device.DeviceDtos.CreateDeviceRequest;
import dev.conduit.server.device.DeviceDtos.AssignDeviceRequest;
import dev.conduit.server.device.DeviceDtos.BatchAssignRequest;
import dev.conduit.server.device.DeviceDtos.BatchAssignResult;
import dev.conduit.server.device.DeviceDtos.DeviceAssignmentView;
import dev.conduit.server.device.DeviceDtos.DeviceCreated;
import dev.conduit.server.device.DeviceDtos.DeviceView;
import dev.conduit.server.device.DeviceDtos.SecretView;
import dev.conduit.server.device.DeviceDtos.UpdateDeviceRequest;
import dev.conduit.server.organization.OrganizationScopeResolver;
import dev.conduit.server.web.PageView;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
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
 * 设备管理 REST 接口（/api/v1/devices），给 UI 的设备列表与详情页使用；业务逻辑在 DeviceService。
 */
@Tag(name = "设备")
@RestController
@RequestMapping("/api/v1/devices")
public class DeviceController {

    private final DeviceService service;
    private final OrganizationScopeResolver scopes;
    private final DeviceAssignmentService assignments;
    private final ObjectMapper json;

    public DeviceController(DeviceService service, OrganizationScopeResolver scopes, DeviceAssignmentService assignments,
                            ObjectMapper json) {
        this.service = service;
        this.scopes = scopes;
        this.assignments = assignments;
        this.json = json;
    }

    /**
     * 分页列出设备。可选筛选：productKey、keyword（名称或 deviceKey）、status（ENABLED|DISABLED|RETIRED）、
     * online（true|false）、reported（RECENT|STALE|NEVER，RECENT 为最近 1 小时内有上报）、
     * createdFrom（毫秒，含）、createdTo（毫秒，不含）、access（DIRECT|GATEWAY，V0.4-D：未绑定 / 已绑定网关）。非法参数返回 400；online / reported 依赖 Redis，Redis 不可用时返回 503。
     * <p>V0.6-A 组织范围：projectCode | siteCode | assetCode 至多一个（否则 400 INVALID_FILTER）；站点含其下全部资产的设备；
     * includeDescendants 缺省 true，只对 assetCode 有意义，false 时只列直接挂在该资产上的设备；
     * 编码不存在或调用者看不到该对象 400 ORGANIZATION_NOT_FOUND。
     * <p>sort（V0.6-A）：缺省按 id 倒序；{@code name} 按名称升序、deviceKey 兜底；其他值 400 INVALID_FILTER。
     */
    @GetMapping
    public PageView<DeviceView> list(@RequestParam(required = false) String productKey,
                                     @RequestParam(required = false) String keyword,
                                     @RequestParam(required = false) String status,
                                     @RequestParam(required = false) String online,
                                     @RequestParam(required = false) String reported,
                                     @RequestParam(required = false) String createdFrom,
                                     @RequestParam(required = false) String createdTo,
                                     @RequestParam(required = false) String access,
                                     @RequestParam(required = false) String protocol,
                                     @RequestParam(required = false) String projectCode,
                                     @RequestParam(required = false) String siteCode,
                                     @RequestParam(required = false) String assetCode,
                                     @RequestParam(required = false) Boolean includeDescendants,
                                     @RequestParam(required = false) String sort,
                                     @RequestParam(defaultValue = "1") @Min(value = 1, message = "{validation.min1}") int page,
                                     @RequestParam(defaultValue = "10") @Min(value = 1, message = "{validation.min1}") @Max(value = 100, message = "{validation.max100}") int size) {
        DeviceFilter filter = DeviceFilter.parse(productKey, keyword, status, online, reported, createdFrom, createdTo, access, protocol);
        DeviceSort order = DeviceSort.parse(sort);
        return service.list(filter, scopes.resolve(projectCode, siteCode, assetCode, includeDescendants), order, page, size);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public DeviceCreated create(@Valid @RequestBody CreateDeviceRequest request) {
        return service.create(request);
    }

    @GetMapping("/{deviceKey}")
    public DeviceView get(@PathVariable String deviceKey) {
        return service.get(deviceKey);
    }

    @PutMapping("/{deviceKey}")
    public DeviceView update(@PathVariable String deviceKey, @Valid @RequestBody UpdateDeviceRequest request) {
        return service.update(deviceKey, request);
    }

    @GetMapping("/{deviceKey}/assignment")
    public DeviceAssignmentView assignment(@PathVariable String deviceKey) {
        return service.assignment(deviceKey);
    }

    /**
     * 批量调整设备归属（V0.6-A）：去重后 1～200 台移到同一站点或站点内资产，全有或全无；
     * 有设备不存在 / 无权或已退役时 400 ASSIGNMENT_INVALID（带 errors），无一改动。
     * 请求体经 {@link BatchRequestReader} 严格读取：未知字段 400 UNKNOWN_FIELD（拼错的 assetCode 不能被静默忽略而把设备挂回站点）。
     */
    @PostMapping("/assignment/batch")
    public BatchAssignResult assignBatch(@AuthenticationPrincipal AuthPrincipal actor,
                                         @RequestBody(required = false) JsonNode body) {
        return assignments.assign(actor, BatchRequestReader.read(json, body, BatchAssignRequest.class));
    }

    @PutMapping("/{deviceKey}/assignment")
    public DeviceAssignmentView assign(@PathVariable String deviceKey,
                                       @Valid @RequestBody AssignDeviceRequest request) {
        return service.assign(deviceKey, request);
    }

    @PostMapping("/{deviceKey}/reset-secret")
    public SecretView resetSecret(@PathVariable String deviceKey) {
        return service.resetSecret(deviceKey);
    }

    /** 退役设备（不可逆，需要 device.manage）；已退役 409 DEVICE_RETIRED。 */
    @PostMapping("/{deviceKey}/retire")
    public DeviceView retire(@AuthenticationPrincipal AuthPrincipal actor, @PathVariable String deviceKey) {
        return service.retire(actor, deviceKey);
    }

    @DeleteMapping("/{deviceKey}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String deviceKey) {
        service.delete(deviceKey);
    }
}
