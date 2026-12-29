package dev.conduit.server.overview;

import dev.conduit.server.auth.SessionIssued;
import dev.conduit.server.platform.PlatformHomeService;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.PlatformStatsMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 提前在后台读设备统计，不让第一个打开页面的人等：server 启动后读设备多的租户与平台首页，
 * 用户登录、进入或退出租户时再确认一次。
 */
@Component
class HomeWarmup {

    private static final Logger log = LoggerFactory.getLogger(HomeWarmup.class);

    private final TenantDevices devices;
    private final PlatformHomeService platform;
    private final PlatformStatsMapper stats;

    HomeWarmup(TenantDevices devices, PlatformHomeService platform, PlatformStatsMapper stats) {
        this.devices = devices;
        this.platform = platform;
        this.stats = stats;
    }

    /** 启动后预读；失败不影响启动，用到时再读。 */
    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        try {
            TenantContext.callAsSystem("home-warm-up",
                    () -> stats.largeTenants(TenantDevices.REAL_TIME_LIMIT, Snapshots.KEEP_IDLE))
                    .forEach(t -> devices.warm(t.tenantId()));
            platform.warm();
        } catch (RuntimeException e) {
            log.warn("Home warm-up at startup skipped: {}", e.toString());
        }
    }

    @EventListener
    void onSession(SessionIssued event) {
        try {
            if (event.principal().tenantId() != null) {
                devices.warm(event.principal().tenantId());
            } else {
                platform.warm();
            }
        } catch (RuntimeException e) {
            log.debug("Home warm-up skipped: {}", e.toString());
        }
    }
}
