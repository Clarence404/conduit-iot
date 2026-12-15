package dev.conduit.server.device.gateway;

import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;

/**
 * 按在线状态的来源选下行路由（V0.4-D spec 8）：子设备经网关在线（{@code via = gateway:{gwDk}}）时经该网关下发，
 * 其余（直连在线、离线、无记录）走直连 topic。路由在下发时刻确定并写进下行条目；之后子设备切换接入方式，按现有语义得到
 * NO_SUBSCRIBER / 结果未知。
 * <p><b>下发前复核绑定</b>：「经网关在线」只是尽力维护的状态——解绑 / 删除网关时写出的下线失败只记 WARN，子设备可能停留在
 * 「经旧网关在线」；普通删除的网关 Key 不进保留表，可能被别的租户复用。所以经网关路由只在以下都成立时才采用：网关身份存在
 * （productKey 取身份缓存，未命中回源，见 {@link DeviceIdentityLookup#findForDownlink}）、与子设备同租户、子设备的
 * {@code gateway_device_id} 等于该网关的设备 id、网关设备启用（停用 / 退役都不行）且网关所在租户启用（终审 I2）。任一不满足退回直连（子设备没有直连会话时 transport 得到 NO_SUBSCRIBER），
 * 记 DEBUG。不会把子设备的指令或文档发给它已不属于的网关，也不会跨租户。
 */
@Component
public class DownlinkRouter {

    /** 错误码：子设备经网关在线，本期不支持经网关的操作（凭据轮换、OTA，V0.4-D spec 8）。 */
    public static final String SUB_DEVICE_VIA_GATEWAY = "SUB_DEVICE_VIA_GATEWAY";

    private static final Logger log = LoggerFactory.getLogger(DownlinkRouter.class);

    private final PresenceStore presence;
    private final DeviceIdentityLookup identities;

    public DownlinkRouter(PresenceStore presence, DeviceIdentityLookup identities) {
        this.presence = presence;
        this.identities = identities;
    }

    /**
     * 读设备当前的在线状态并选路由（多一次 Redis 读；经网关在线时另取子设备身份复核绑定）。读失败的异常原样抛出。
     * 子设备身份不存在时退回直连。
     */
    public DownlinkRoute current(String deviceKey) {
        Optional<Presence> state = presence.get(deviceKey);
        if (gatewayOf(state) == null) {
            return DownlinkRoute.DIRECT;
        }
        Optional<DeviceIdentity> child = identities.findForDownlink(deviceKey);
        if (child.isEmpty()) {
            log.debug("Sub-device {} not found for downlink route, falling back to direct", deviceKey);
            return DownlinkRoute.DIRECT;
        }
        return forPresence(state, deviceKey, child.get().tenantId(), child.get().gatewayDeviceId());
    }

    /**
     * 按已读到的在线状态选路由：在线且来源为网关、且绑定复核通过（见类注释）→ 经该网关；否则直连。
     * 直连与离线不查任何身份。
     *
     * @param deviceKey       子设备 Key（日志用）
     * @param tenantId        子设备所属租户（可信：取自设备行或身份缓存）
     * @param gatewayDeviceId 子设备当前绑定的网关设备 id，未绑定为 null
     */
    public DownlinkRoute forPresence(Optional<Presence> state, String deviceKey, long tenantId, Long gatewayDeviceId) {
        String gateway = gatewayOf(state);
        if (gateway == null) {
            return DownlinkRoute.DIRECT;
        }
        Optional<DeviceIdentity> gw = identities.findForDownlink(gateway);
        if (gw.isEmpty()) {
            log.debug("Gateway {} of sub-device {} not found, falling back to direct", gateway, deviceKey);
            return DownlinkRoute.DIRECT;
        }
        DeviceIdentity g = gw.get();
        if (g.tenantId() != tenantId || g.deviceId() == null || !Objects.equals(g.deviceId(), gatewayDeviceId)) {
            log.debug("Sub-device {} no longer bound to gateway {}, falling back to direct", deviceKey, gateway);
            return DownlinkRoute.DIRECT;
        }
        if (!g.enabled() || !g.tenantActive()) {
            log.debug("Gateway {} of sub-device {} disabled or its tenant inactive, falling back to direct", gateway,
                    deviceKey);
            return DownlinkRoute.DIRECT;
        }
        return DownlinkRoute.viaGateway(g.productKey(), gateway);
    }

    /** 在线状态是否为「经网关在线」（凭据轮换与 OTA 不支持经网关，spec 8）。 */
    public static boolean onlineViaGateway(Optional<Presence> state) {
        return gatewayOf(state) != null;
    }

    /** 在线且来源为网关时返回网关 Key，否则 null。 */
    private static String gatewayOf(Optional<Presence> state) {
        return state.filter(Presence::online).map(p -> PresenceStore.gatewayKeyOf(p.via())).orElse(null);
    }
}
