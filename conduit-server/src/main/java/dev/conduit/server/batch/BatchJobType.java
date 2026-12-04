package dev.conduit.server.batch;

/**
 * 批量任务类型（V0.4-A3 spec 2，V0.4-B 增加 ROTATE_SECRET）。以后的 OTA、配置灰度作为新的取值加入，执行器按类型分派；
 * 分派处一律用对本枚举的穷举 {@code switch} 表达式（不写 default），新增类型漏处理即编译失败。
 */
public enum BatchJobType {
    /** 批量设期望值：对每台设备调用 A2 的单设备修改逻辑，离线设备照常写入、等上线确认。 */
    SET_DESIRED,
    /** 批量调用服务：对每台设备调用 A1 的单设备下发逻辑，离线设备在截止前等它上线再发。 */
    INVOKE_SERVICE,
    /** 批量轮换密钥：对每台设备调用在线轮换的发起逻辑，离线设备在截止前等它上线再发，结果取轮换记录状态。 */
    ROTATE_SECRET;

    /**
     * 圈选设备与逐台预检、调用时所需的权限点：执行身份对设备须持有它，范围拦截器据此过滤。
     * SET_DESIRED / INVOKE_SERVICE 为 {@code device.command}，ROTATE_SECRET 为 {@code device.secret.rotate}。
     */
    public String targetPermission() {
        return switch (this) {
            case SET_DESIRED, INVOKE_SERVICE -> "device.command";
            case ROTATE_SECRET -> "device.secret.rotate";
        };
    }

    /**
     * 是否在开始设备前先批量读在线状态：离线设备只推后重试、不认领、不耗令牌（INVOKE_SERVICE、ROTATE_SECRET）。
     * SET_DESIRED 对离线设备照常写入，不需要。
     */
    public boolean needsOnlineCheck() {
        return switch (this) {
            case SET_DESIRED -> false;
            case INVOKE_SERVICE, ROTATE_SECRET -> true;
        };
    }
}
