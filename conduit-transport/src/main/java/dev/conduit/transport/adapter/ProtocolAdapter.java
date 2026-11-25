package dev.conduit.transport.adapter;

import dev.conduit.transport.downlink.DispatchOutcome;

import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;

/**
 * 协议适配器：把某种设备协议的消息转换为 RawMessage 投递到总线。新增协议（HTTP、Modbus TCP 等）只需新增一个实现。
 * 生命周期由身份池分配器 IdentityAllocator 驱动：每个适配器对应一个身份，本实例持有该身份时启动，
 * 失去身份或进程停止时立即停止；同一实例可多次 start / stop。
 */
public interface ProtocolAdapter {

    /** 适配器名称，用于日志。 */
    String name();

    /**
     * 建立连接并开始接收，就绪（连接与订阅都成功）后才返回。
     *
     * @param stillValid 启动是否仍然有效（例如本实例仍持有该身份）；适配器在发出连接请求前与订阅前各检查一次，
     *                   为 false 时放弃并抛异常，避免失去身份后仍连上 broker 顶掉新持有者的会话
     * @throws IllegalStateException 连接或订阅失败、超时、启动已失效或被并发 stop；资源已清理，调用方可稍后重试
     */
    void start(BooleanSupplier stillValid);

    /** 无条件启动，等价于 start(() -> true)。 */
    default void start() {
        start(() -> true);
    }

    /** 立即停止接收并断开，幂等；可与进行中的 start 并发调用，使其失败返回。 */
    void stop();

    /** 当前是否已连接并在接收。 */
    boolean isConnected();

    /** 连接已断开且不会自行恢复（断线、会话被接管等），需由调用方 stop 后重新 start。 */
    boolean needsRestart();

    /**
     * 经本适配器的连接向设备下发一条消息（QoS 1，带 MQTT 5 消息过期间隔），供下行指令使用。
     * 默认实现不支持下发，返回以 {@link UnsupportedOperationException} 异常完成的 future。
     *
     * @param topic         完整 topic，如 {@code conduit/{pk}/{dk}/down/service}
     * @param payload       报文
     * @param expirySeconds 消息过期间隔（秒，至少 1）：设备离线但会话仍在时，到期即被 broker 丢弃
     * @return broker 的应答结论；未连接、PUBACK 错误码、断线等以异常完成
     */
    default CompletableFuture<DispatchOutcome> publishDownlink(String topic, byte[] payload, long expirySeconds) {
        return CompletableFuture.failedFuture(
                new UnsupportedOperationException(name() + " does not support downlink publishing"));
    }
}
