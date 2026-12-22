package dev.conduit.server.report;

/** 报表运行状态（V0.6-C spec 5.4）：待生成 → 生成中 → 待发送 → 已发送；失败与跳过为终态。 */
public enum RunState {
    PENDING,
    GENERATING,
    READY,
    SENT,
    FAILED,
    SKIPPED
}
