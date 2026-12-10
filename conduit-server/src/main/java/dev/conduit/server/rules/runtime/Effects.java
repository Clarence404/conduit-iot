package dev.conduit.server.rules.runtime;

/**
 * 处理器回调可用的效果接口，由引擎为当前处理器绑定（处理器 id 已隐含）。
 */
public interface Effects {

    /** 登记（或替换同键的）定时器；fireAt 必须由事件数据算出，不得取当前时间。 */
    void schedule(String deviceKey, String instanceKey, long fireAt);

    /** 取消该（设备，实例）的定时器；不存在时无操作。 */
    void cancelTimers(String deviceKey, String instanceKey);

    /** 发出带确定性键的副作用，重放时键必须相同。 */
    void sideEffect(String effectKey, SideEffect action);
}
