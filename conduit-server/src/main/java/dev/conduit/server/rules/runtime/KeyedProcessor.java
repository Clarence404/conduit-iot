package dev.conduit.server.rules.runtime;

import java.util.Set;

/**
 * 按（设备，处理器，实例键）保存状态的规则处理器接口（spec 6.2）。
 * 处理器是「规则类型」，实例键是「规则实例」。实现必须确定性：同一事件序列在全新状态上重放，
 * 必须得到相同的状态与相同的副作用键；除 {@code onTimer} 的触发时刻外不得读取墙上时钟，
 * 定时器的 {@code fireAt} 必须由事件数据算出。
 *
 * @param <S> 单个（设备，实例）的状态类型
 */
public interface KeyedProcessor<S> {

    /** 处理器类型的稳定标识，如 "threshold-duration"；存档以它识别状态归属。 */
    String id();

    /** 该设备当前适用的实例键集合（如规则 id）；不再出现的实例，其状态会被运行时丢弃。 */
    Set<String> instanceKeys(DeviceEvent e);

    /** 处理一条消息；state 在首次出现时为 null；返回 null 表示不保留状态。 */
    S onMessage(DeviceEvent e, String instanceKey, S state, Effects fx);

    /** 定时器到期回调，语义同 {@link #onMessage}。 */
    S onTimer(DeviceTimer t, String instanceKey, S state, Effects fx);

    /** 实例配置的版本号；运行时据此判断是否调用 {@link #onConfigChanged}。默认 0 表示配置不会变化。 */
    default long configVersion(String instanceKey) {
        return 0L;
    }

    /** 实例配置版本变化后，在处理该设备下一条消息之前调用一次；默认不改变状态。 */
    default S onConfigChanged(String instanceKey, S state, Effects fx) {
        return state;
    }

    /** 序列化状态；格式由处理器负责并自带格式版本。 */
    byte[] encode(S state);

    /** 反序列化状态，须能读旧版本格式。 */
    S decode(byte[] bytes);
}
