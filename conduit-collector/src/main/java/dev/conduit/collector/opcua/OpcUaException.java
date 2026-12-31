package dev.conduit.collector.opcua;

import dev.conduit.collector.poll.ReadError;

/** 连不上或整个请求失败，已归到给用户看的原因；{@link #getMessage()} 是 OPC UA 的状态码名称或简短说明，不含密码。 */
public final class OpcUaException extends Exception {

    private final ReadError reason;

    OpcUaException(ReadError reason, String detail) {
        super(detail);
        this.reason = reason;
    }

    public ReadError reason() {
        return reason;
    }
}
