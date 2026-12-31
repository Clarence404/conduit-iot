package dev.conduit.common.message;

/**
 * 上行消息的接入方式标记（V1.1-A）。没有这个属性的是 MQTT；transport 收到 HTTP、CoAP 上报时写 {@code via=http}、
 * {@code via=coap}，设备自己无法设置消息属性。这两种设备没有连接，在线状态按「多久没上报」判断，不能下发。
 */
public final class UplinkVia {

    /** {@link RawMessage#attributes()} 中的键。 */
    public static final String ATTRIBUTE = "via";
    /** 经 HTTP 上报；也是在线状态里的来源值。 */
    public static final String HTTP = "http";

    /** 经 CoAP 上报（V1.1-D）；也是在线状态里的来源值。 */
    public static final String COAP = "coap";

    private UplinkVia() {
    }

    /** 消息的接入方式没有连接时返回它（http / coap），MQTT 返回 null。 */
    public static String connectionless(RawMessage message) {
        String via = message.attributes().get(ATTRIBUTE);
        return isConnectionless(via) ? via : null;
    }

    /** 是否为没有连接的接入方式。 */
    public static boolean isConnectionless(String via) {
        return HTTP.equals(via) || COAP.equals(via);
    }
}
