package dev.conduit.server.device.gateway;

import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 按在线状态的来源选下行路由（V0.4-D spec 8）：子设备经网关在线（{@code via = gateway:{gwDk}}）时经该网关下发，
 * 其余（直连在线、离线、无记录）走直连 topic。路由在下发时刻确定并写进下行条目；之后子设备切换接入方式，按现有语义得到
 * NO_SUBSCRIBER / 结果未知。
 * <p>网关的 productKey 取身份缓存（未命中回源，见 {@link DeviceIdentityLookup#findForDownlink}）。网关身份已不存在
 * （网关刚被删除，级联下线尚未处理）时退回直连并记 DEBUG：子设备没有直连会话时 transport 得到 NO_SUBSCRIBER。
 * 不比较网关与子设备的租户：经网关的在线状态只在流水线通过绑定校验（同租户、已绑定）之后才写入。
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

    /** 读设备当前的在线状态并选路由（多一次 Redis 读）；读失败的异常原样抛出。 */
    public DownlinkRoute current(String deviceKey) {
        return forPresence(presence.get(deviceKey));
    }

    /** 按已读到的在线状态选路由：在线且来源为网关 → 经该网关；否则直连。 */
    public DownlinkRoute forPresence(Optional<Presence> state) {
        String gateway = state.filter(Presence::online).map(p -> PresenceStore.gatewayKeyOf(p.via())).orElse(null);
        return gateway == null ? DownlinkRoute.DIRECT : forGateway(gateway);
    }

    /** 经指定网关的路由；网关身份不存在时退回直连（见类注释）。 */
    public DownlinkRoute forGateway(String gatewayKey) {
        Optional<String> productKey = identities.findForDownlink(gatewayKey).map(DeviceIdentity::productKey);
        if (productKey.isEmpty()) {
            log.debug("Gateway {} not found for downlink route, falling back to direct", gatewayKey);
            return DownlinkRoute.DIRECT;
        }
        return DownlinkRoute.viaGateway(productKey.get(), gatewayKey);
    }

    /** 在线状态是否为「经网关在线」（凭据轮换与 OTA 不支持经网关，spec 8）。 */
    public static boolean onlineViaGateway(Optional<Presence> state) {
        return state.filter(Presence::online).map(p -> PresenceStore.gatewayKeyOf(p.via()) != null).orElse(false);
    }
}
