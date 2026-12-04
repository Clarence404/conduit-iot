package dev.conduit.server.batch;

/**
 * 任务暂停原因（V0.4-A3 spec 4.1）。数据库约束保证 PAUSED 状态必有原因。
 */
public enum PauseReason {
    /** 人工暂停。 */
    MANUAL,
    /** 灰度首批结束，等人工确认后继续。 */
    CANARY,
    /** 失败率超过阈值（只统计上次继续之后结束的设备）。 */
    THRESHOLD,
    /** 执行身份已无权限或已停用（spec 7），须由有权限的人继续。 */
    PERMISSION,
    /** 批量升级的固件包已被删除（V0.4-C spec 第 5 节），换包须新建任务。 */
    PACKAGE_DELETED
}
