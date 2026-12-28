package dev.conduit.server.overview;

import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.overview.HomeDtos.ActivityView;
import dev.conduit.server.overview.HomeDtos.StatusView;
import dev.conduit.server.overview.OverviewDtos.OverviewView;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 首页总览 REST 接口（GET /api/v1/overview 及其下 status、activity），只读、按当前登录租户统计；逻辑在 OverviewService。
 */
@Tag(name = "总览")
@RestController
@RequestMapping("/api/v1/overview")
public class OverviewController {

    private final OverviewService service;
    private final HomeService home;

    public OverviewController(OverviewService service, HomeService home) {
        this.service = service;
        this.home = home;
    }

    /** 当前租户的总览。 */
    @GetMapping
    public OverviewView get() {
        return service.overview();
    }

    /** 首页：告警概况、需要关注的设备、站点状态；没有权限的部分为 null。 */
    @GetMapping("/status")
    public StatusView status(@AuthenticationPrincipal AuthPrincipal actor) {
        return home.status(actor);
    }

    /** 首页：近 24 小时上报条数（近似数）与近 7 天新增告警；没有权限的部分为 null。 */
    @GetMapping("/activity")
    public ActivityView activity() {
        return home.activity();
    }
}
