package dev.conduit.server.batch;

/**
 * 批量任务类型（V0.4-A3 spec 2）。以后的 OTA、配置灰度、凭据轮换作为新的取值加入，执行器按类型分派。
 */
public enum BatchJobType {
    /** 批量设期望值：对每台设备调用 A2 的单设备修改逻辑，离线设备照常写入、等上线确认。 */
    SET_DESIRED,
    /** 批量调用服务：对每台设备调用 A1 的单设备下发逻辑，离线设备在截止前等它上线再发。 */
    INVOKE_SERVICE
}
