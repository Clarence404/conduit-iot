package dev.conduit.collector;

/** 发往平台的通道：在网关自己的上行 topic 下以 QoS 1 发布。未连接时返回 false，由调用方稍后再发。 */
@FunctionalInterface
public interface Uplink {

    /** @param suffix topic 后缀，如 {@code up/sub/property} */
    boolean publish(String suffix, byte[] payload);
}
