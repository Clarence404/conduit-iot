package dev.conduit.server.rules.runtime;

import io.swagger.v3.oas.annotations.tags.Tag;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.CounterResponse;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.LayoutView;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.ScaleRequest;
import dev.conduit.server.rules.runtime.RulesRuntimeDtos.StatusView;
import dev.conduit.server.rules.runtime.builtin.Counter;
import dev.conduit.server.rules.runtime.builtin.DeviceCounterQuery;
import dev.conduit.server.web.ApiException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 规则运行时的平台接口（V0.5-A）：状态、扩容、设备自检计数。路径都在 {@code /api/v1/platform/**} 下，
 * 由 SecurityConfig 统一限定为未代入的平台管理员（租户管理员 403）。
 * 本类不依赖运行时专有 bean：计数查询只在本实例启用运行时时存在，缺失时返回 503。
 */
@Tag(name = "规则运行时", description = "布局、扩容与运行状态")
@RestController
public class RulesRuntimeController {

    private final RulesRuntimeService service;
    private final ObjectProvider<DeviceCounterQuery> counters;

    public RulesRuntimeController(RulesRuntimeService service, ObjectProvider<DeviceCounterQuery> counters) {
        this.service = service;
        this.counters = counters;
    }

    /** 布局、各流与存活实例的状态（数据来自数据库与 Redis，任一实例都能回答）。 */
    @GetMapping("/api/v1/platform/rules-runtime")
    public StatusView status() {
        return service.status();
    }

    /** 流条数翻倍；错误码见 {@link RulesRuntimeService#scale}。 */
    @PostMapping("/api/v1/platform/bus/layout")
    public LayoutView scale(@AuthenticationPrincipal AuthPrincipal principal, @RequestBody ScaleRequest request) {
        return service.scale(request == null ? null : request.streams(), principal == null ? null : principal.username());
    }

    /**
     * 设备自检计数；该设备还没有计数数据返回 404。
     *
     * @throws ApiException 404 无数据；503 本实例未启用规则运行时（无法解码状态）
     */
    @GetMapping("/api/v1/platform/rules-runtime/devices/{deviceKey}/counter")
    public CounterResponse counter(@PathVariable String deviceKey) {
        DeviceCounterQuery query = counters.getIfAvailable();
        if (query == null) {
            throw ApiException.of(HttpStatus.SERVICE_UNAVAILABLE, "RUNTIME_DISABLED");
        }
        DeviceCounterQuery.CounterView view = query.find(deviceKey)
                .orElseThrow(() -> ApiException.notFound("PROBE_COUNTER_NOT_FOUND"));
        Counter c = view.counter();
        return new CounterResponse(deviceKey, c.messages(), c.rawProperties(), c.dedupProperties(),
                c.maxTs() == Long.MIN_VALUE ? null : c.maxTs(), c.connects(), c.disconnects(),
                view.updatedAt().toEpochMilli());
    }
}
