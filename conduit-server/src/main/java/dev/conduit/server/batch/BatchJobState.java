package dev.conduit.server.batch;

/**
 * 批量任务状态（V0.4-A3 spec 4.1）。{@link #CREATED} 只是数据库瞬态：创建即开始，接口插入时直接为 {@link #RUNNING}。
 * {@link #COMPLETED} / {@link #CANCELLED} / {@link #EXPIRED} 为终态，不可再操作，但在结果跟踪期内已下发设备的结果仍会推进。
 */
public enum BatchJobState {
    CREATED,
    RUNNING,
    PAUSED,
    COMPLETED,
    CANCELLED,
    EXPIRED;

    /** 是否终态（不可暂停 / 继续 / 取消）。 */
    public boolean terminal() {
        return this == COMPLETED || this == CANCELLED || this == EXPIRED;
    }

    /** 是否活跃（计入每租户活跃任务上限）：RUNNING 或 PAUSED。 */
    public boolean active() {
        return this == RUNNING || this == PAUSED;
    }
}
