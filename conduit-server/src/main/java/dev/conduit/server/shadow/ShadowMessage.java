package dev.conduit.server.shadow;

/**
 * 设备经 {@code up/shadow} 上报的影子报文（V0.4-A2 spec 4.2），由 {@link ShadowMessageParser} 解析得出。
 *
 * @param method   ack（确认 / 拒绝某版本的期望值文档）或 get（请求平台下发当前文档）
 * @param version  ack 针对的文档版本（非负）；get 为 0
 * @param code     ack 的结果码：0 已应用，非 0 拒绝；get 为 0
 * @param message  拒绝原因（可空，最长 256 字符）
 * @param property 拒绝时指出的出错属性标识（可空，最长 64 字符）
 */
public record ShadowMessage(Method method, long version, int code, String message, String property) {

    /** 报文方法。 */
    public enum Method {
        /** 设备确认或拒绝某版本。 */
        ACK,
        /** 设备请求当前文档。 */
        GET
    }

    /** 是否是 code = 0 的成功确认。 */
    public boolean accepted() {
        return method == Method.ACK && code == 0;
    }
}
