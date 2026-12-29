package dev.conduit.server.device;

import dev.conduit.common.command.DisconnectRequest;
import dev.conduit.common.command.DownlinkBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.UUID;

/**
 * 设备不再允许接入（停用、退役、删除、重置密钥、租户停用）后请求断开它的 MQTT 连接（V0.8-D）：写下行流，由 transport 执行。
 *
 * <p>必须在数据库提交、身份缓存清除之后调用，否则设备重连时仍会按旧状态放行。尽力而为：写不进去只记 WARN，
 * 设备的上报照样被流水线拒收，下次重连时被拒。
 */
@Component
public class DeviceDisconnector {

    /** EMQX 管理接口不可用时重试多久。 */
    static final Duration RETRY_FOR = Duration.ofMinutes(5);
    private static final Logger log = LoggerFactory.getLogger(DeviceDisconnector.class);

    private final DownlinkBus downlink;
    private final Clock clock;

    public DeviceDisconnector(DownlinkBus downlink, Clock clock) {
        this.downlink = downlink;
        this.clock = clock;
    }

    /**
     * 请求断开这些设备；没有连接的设备由 EMQX 忽略。
     *
     * @param reason 原因，只用于日志，如 device disabled
     */
    public void disconnect(Collection<String> deviceKeys, String reason) {
        if (deviceKeys.isEmpty()) {
            return;
        }
        String id = "k-" + UUID.randomUUID();
        try {
            DisconnectRequest.toCommands(id, deviceKeys, clock.millis() + RETRY_FOR.toMillis())
                    .forEach(downlink::publish);
            log.info("Requested disconnecting {} device(s): reason={}, request={}", deviceKeys.size(), reason, id);
        } catch (RuntimeException e) {
            log.warn("Could not request disconnecting {} device(s), they stay connected until they reconnect: "
                    + "reason={}: {}", deviceKeys.size(), reason, e.toString());
        }
    }
}
