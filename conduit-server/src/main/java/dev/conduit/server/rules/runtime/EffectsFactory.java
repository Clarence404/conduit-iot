package dev.conduit.server.rules.runtime;

/**
 * 为一次处理器回调创建绑定到（槽状态，设备，处理器）的 {@link Effects}。
 * 定时器写入槽状态；副作用转发给实现（测试用内存记录，正式使用带栅栏的事务汇）。
 */
@FunctionalInterface
public interface EffectsFactory {

    /** 创建 Effects。 */
    Effects create(SlotState state, String deviceKey, String processorId);
}
