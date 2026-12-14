package dev.conduit.server.pipeline;

import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.device.DeviceIdentity;

import java.util.Collection;
import java.util.Map;

/**
 * 经网关上报的子设备消息的绑定校验（V0.4-D spec 6.3），流水线与规则运行时共用。
 *
 * <p>transport 拆分网关批量报文时给每条子设备消息加属性 {@code gateway={gwDk}}、productKey 留空。server 用身份缓存
 * 取子设备与网关的身份（与其他设备一起批量 MGET），<b>每条</b>校验：子设备存在、其 {@code gatewayDeviceId} 等于网关的设备 id、
 * 两者同租户、网关设备启用（停用 / 退役都不行）、网关所在租户启用；不满足抛 {@link DeadReason#SUB_DEVICE_NOT_BOUND}。
 * 绑定变化提交后清子设备身份缓存，因此改绑、解绑下一条消息即生效。子设备自身停用 / 退役不在这里判断，由调用方按直连规则
 * 报 DEVICE_DISABLED（spec 6.3）。
 *
 * <p>例外：
 * <ul>
 *   <li>{@link MessageType#PRESENCE_DISCONNECTED} 不校验绑定（解绑在下线之前发生，旧网关的下线必须仍能生效），只要求子设备存在、
 *       且与网关同租户；网关身份已不存在时也接受——删除网关后为子设备写出的下线必须生效。这样放宽没有越权风险：
 *       下线按来源匹配（spec 7），只能撤销经该网关的在线；网关身份为空只会出现在网关被删除之后（保留表只记录退役设备，
 *       普通删除后 Key 可以复用）；Key 被别的租户复用时网关身份存在、租户不同，仍按跨租户拒绝；被同租户复用时得到的权限
 *       不超过「网关身份存在」分支本来就允许的（同租户即可下线）；迟到的级联下线 since 更早，被在线状态脚本拒绝。
 *       这条豁免只适用于流水线（在线状态有 via 守护）；规则运行时用 {@link #verifyStrict}，经网关的下线也要通过完整校验，
 *       server 写出的级联 / 解绑下线除外。</li>
 *   <li>{@link MessageType#COMMAND_DISPATCH} 是 transport 自己写的发送报告（可信），不校验、原样返回。</li>
 * </ul>
 * 校验通过后返回 productKey 换成子设备身份中的值的消息（不信任 topic），之后与直连消息同路处理。
 */
public final class GatewayBinding {

    /** 子设备消息上的网关 Key 属性名（transport 拆分时写入）。 */
    public static final String ATTR_GATEWAY = "gateway";
    /** server 写出的级联 / 解绑下线上的来源属性名（transport 从不写这个属性）。 */
    public static final String ATTR_SOURCE = "source";
    /** source：网关掉线级联。 */
    public static final String SOURCE_CASCADE = "cascade";
    /** source：解绑、删除网关、停用或退役网关。 */
    public static final String SOURCE_UNBIND = "unbind";

    private GatewayBinding() {
    }

    /** 消息的网关 Key；直连消息（没有或为空）返回 null。 */
    public static String gatewayKey(RawMessage message) {
        String gw = message.attributes().get(ATTR_GATEWAY);
        return gw == null || gw.isEmpty() ? null : gw;
    }

    /** 把校验这条消息需要的身份 Key 加入 keys：设备 Key，经网关的另加网关 Key。 */
    public static void collectKeys(RawMessage message, Collection<String> keys) {
        keys.add(message.deviceKey());
        String gw = gatewayKey(message);
        if (gw != null) {
            keys.add(gw);
        }
    }

    /**
     * 身份查询结果里是否已有校验这条消息需要的全部 Key（设备，经网关的另需网关）。
     * 用于「身份批量查询暂时失败」时判断该条是否只能留待重投。
     */
    public static boolean hasIdentities(RawMessage message, Map<String, DeviceIdentity> identities) {
        if (!identities.containsKey(message.deviceKey())) {
            return false;
        }
        String gw = gatewayKey(message);
        return gw == null || identities.containsKey(gw);
    }

    /**
     * 校验一条消息的绑定关系。
     *
     * @param identities 身份查询结果（Key → 身份），须含子设备与网关的 Key（查不到的视为不存在）
     * @return 直连消息与发送报告原样返回；经网关且通过校验的返回 productKey 取自子设备身份的新消息
     * @throws DecodeException 原因 {@link DeadReason#SUB_DEVICE_NOT_BOUND}
     */
    public static RawMessage verify(RawMessage message, Map<String, DeviceIdentity> identities) {
        String gwKey = gatewayKey(message);
        if (gwKey == null || message.type() == MessageType.COMMAND_DISPATCH) {
            return message;
        }
        DeviceIdentity child = identities.get(message.deviceKey());
        DeviceIdentity gateway = identities.get(gwKey);
        if (child == null) {
            throw notBound(message, gwKey, "sub-device not found");
        }
        if (message.type() == MessageType.PRESENCE_DISCONNECTED) {
            if (gateway != null && gateway.tenantId() != child.tenantId()) {
                throw notBound(message, gwKey, "tenant mismatch");
            }
            return withProductKey(message, child.productKey());
        }
        return checkBound(message, gwKey, child, gateway);
    }

    /**
     * 与 {@link #verify} 相同，但经网关的 {@link MessageType#PRESENCE_DISCONNECTED} 也做完整绑定校验，除非它是 server 自己写出的
     * 级联 / 解绑下线（属性 {@code source} 为 {@code cascade} 或 {@code unbind}）。规则运行时使用（V0.4-D 终审 I1）：
     * 在线状态有 via 守护、放宽下线无害，规则状态没有这层守护，同租户任一设备发 {@code up/sub/logout} 或删除网关后的任意子设备
     * Key 都不能进入规则。{@code source} 属性设备无法伪造：transport 构造 RawMessage 时只写固定的 {@code topic} /
     * {@code gateway} / {@code gatewayProductKey}，不从报文取属性。
     *
     * @throws DecodeException 原因 {@link DeadReason#SUB_DEVICE_NOT_BOUND}
     */
    public static RawMessage verifyStrict(RawMessage message, Map<String, DeviceIdentity> identities) {
        String gwKey = gatewayKey(message);
        if (gwKey == null || message.type() != MessageType.PRESENCE_DISCONNECTED || serverSourced(message)) {
            return verify(message, identities);
        }
        DeviceIdentity child = identities.get(message.deviceKey());
        if (child == null) {
            throw notBound(message, gwKey, "sub-device not found");
        }
        return checkBound(message, gwKey, child, identities.get(gwKey));
    }

    /** 是否为 server 写出的级联 / 解绑下线（属性 {@code source} 为 {@code cascade} 或 {@code unbind}）。 */
    public static boolean serverSourced(RawMessage message) {
        String source = message.attributes().get(ATTR_SOURCE);
        return SOURCE_CASCADE.equals(source) || SOURCE_UNBIND.equals(source);
    }

    /** 完整绑定校验：网关存在、同租户、子设备绑定到该网关、网关与其租户启用。 */
    private static RawMessage checkBound(RawMessage message, String gwKey, DeviceIdentity child,
                                         DeviceIdentity gateway) {
        if (gateway == null) {
            throw notBound(message, gwKey, "gateway not found");
        }
        if (gateway.tenantId() != child.tenantId()
                || gateway.deviceId() == null || !gateway.deviceId().equals(child.gatewayDeviceId())) {
            throw notBound(message, gwKey, "not bound to this gateway");
        }
        if (!gateway.enabled() || !gateway.tenantActive()) {
            throw notBound(message, gwKey, "gateway or its tenant disabled");
        }
        return withProductKey(message, child.productKey());
    }

    private static RawMessage withProductKey(RawMessage message, String productKey) {
        if (productKey == null || productKey.equals(message.productKey())) {
            return message;
        }
        return new RawMessage(productKey, message.deviceKey(), message.type(), message.payload(),
                message.receivedAt(), message.attributes());
    }

    private static DecodeException notBound(RawMessage message, String gwKey, String why) {
        return new DecodeException(DeadReason.SUB_DEVICE_NOT_BOUND, message.deviceKey() + " via " + gwKey + ": " + why,
                Map.of("gateway", gwKey));
    }
}
