package dev.conduit.server.rules.runtime;

/**
 * 处理器回调可用的效果接口，由引擎为当前处理器绑定（处理器 id 已隐含）。
 */
public interface Effects {

    /** 登记（或替换同键的）定时器；fireAt 必须由事件数据算出，不得取当前时间。 */
    void schedule(String deviceKey, String instanceKey, long fireAt);

    /** 取消该（设备，实例）的定时器；不存在时无操作。 */
    void cancelTimers(String deviceKey, String instanceKey);

    /**
     * 发出带确定性键的副作用，重放时键必须相同。
     * <p>幂等约定：动作<b>必须</b>在同一事务里、<b>第一步</b>写一行以 effectKey 唯一的记录，之后才做其他写入。
     * 换主重放时撞唯一约束（cause 链上任何位置的 {@code DuplicateKeyException}）视为已做过、不报错，
     * 所以其他写入不得先于键行（否则它们撞上的唯一约束也会被当作已做过）；用 {@code ON CONFLICT DO NOTHING}
     * 写键行也可以，此时动作必须根据影响行数自己跳过其余写入。
     * 副作用未生效（数据库不可用等）时抛出异常，运行时从存档重放这段消息，不会把它当作已处理。
     */
    void sideEffect(String effectKey, SideEffect action);
}
