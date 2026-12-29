package dev.conduit.server.overview;

import dev.conduit.server.auth.SessionIssued;
import dev.conduit.server.platform.PlatformHomeService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 用户登录、进入或退出租户时，提前在后台读首页要用的统计：设备很多时首次读取约半秒，
 * 等页面跳到首页再读，用户就会看到加载过程。
 */
@Component
class HomeWarmup {

    private static final Logger log = LoggerFactory.getLogger(HomeWarmup.class);

    private final TenantDevices devices;
    private final PlatformHomeService platform;

    HomeWarmup(TenantDevices devices, PlatformHomeService platform) {
        this.devices = devices;
        this.platform = platform;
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
