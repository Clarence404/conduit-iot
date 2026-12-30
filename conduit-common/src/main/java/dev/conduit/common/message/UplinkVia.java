package dev.conduit.common.message;

/**
 * 上行消息的接入方式标记（V1.1-A）。没有这个属性的是 MQTT；transport 收到 HTTP 上报时写 {@code via=http}，
 * 设备自己无法设置消息属性。HTTP 设备没有连接，在线状态按「多久没上报」判断，不能下发。
 */
public final class UplinkVia {

    /** {@link RawMessage#attributes()} 中的键。 */
    public static final String ATTRIBUTE = "via";
    /** 经 HTTP 上报；也是在线状态里的来源值。 */
    public static final String HTTP = "http";

    private UplinkVia() {
    }

    /** 这条消息是否经 HTTP 上报。 */
    public static boolean isHttp(RawMessage message) {
        return HTTP.equals(message.attributes().get(ATTRIBUTE));
    }
}
