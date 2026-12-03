package dev.conduit.server.batch;

/**
 * 设备执行记录状态（V0.4-A3 spec 4.2）。
 * <ul>
 *   <li>{@link #PENDING} 待执行；{@link #RUNNING} 已下发、等结果；</li>
 *   <li>{@link #SUCCEEDED} 成功；{@link #FAILED} 设备明确失败、参数不合格或设备拒绝；</li>
 *   <li>{@link #SKIPPED} 停用、已删除、取消、到期未开始、无权；{@link #UNKNOWN} 指令超时、截止时仍未确认。</li>
 * </ul>
 * UNKNOWN 若来自 A1 的暂定终态（NOT_SENT / TIMED_OUT），跟踪期内可被后到证据改写为 SUCCEEDED / FAILED。
 */
public enum BatchItemState {
    PENDING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    SKIPPED,
    UNKNOWN;

    /** 是否已结束（不再是 PENDING / RUNNING）。 */
    public boolean finished() {
        return this != PENDING && this != RUNNING;
    }
}
