package dev.conduit.server.product;

import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;

/**
 * 接入协议（V1.1-D）。产品上选的是「打算用什么」，只决定界面显示哪些设置与示例，不拦截设备；
 * 设备实际用什么按它最近一次怎么连上来判断，见 {@link #actual}。
 */
public enum AccessProtocol {

    MQTT, HTTP, COAP, LWM2M,
    /** 由现场采集程序读取，设备自己不连平台。 */
    MODBUS, OPCUA;

    /** 接口里可以选的；LwM2M 做好之前不开放。 */
    public static final String SELECTABLE = "MQTT|HTTP|COAP|MODBUS|OPCUA";

    /** 是否经现场采集程序。 */
    public boolean collected() {
        return this == MODBUS || this == OPCUA;
    }

    /**
     * 设备实际用的协议，离线后保留最近一次的。
     *
     * @param presence 在线状态记录，从没连过为 null
     * @param product  产品上选的协议：经网关的设备分不出现场用的是什么，产品选了采集类协议就按它
     * @return 从没连过为 null
     */
    public static AccessProtocol actual(Presence presence, AccessProtocol product) {
        if (presence == null) {
            return null;
        }
        String via = presence.via();
        if (PresenceStore.VIA_HTTP.equals(via)) {
            return HTTP;
        }
        if (PresenceStore.VIA_COAP.equals(via)) {
            return COAP;
        }
        return PresenceStore.gatewayKeyOf(via) != null && product.collected() ? product : MQTT;
    }
}
