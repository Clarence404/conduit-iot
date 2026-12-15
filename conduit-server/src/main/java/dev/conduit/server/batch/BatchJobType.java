package dev.conduit.server.batch;

/**
 * 批量任务类型（V0.4-A3 spec 2，V0.4-B 增加 ROTATE_SECRET，V0.4-C 增加 UPGRADE_FIRMWARE）。以后的配置灰度作为新的取值加入，
 * 执行器按类型分派；分派处一律用对本枚举的穷举 {@code switch} 表达式（不写 default），新增类型漏处理即编译失败。
 */
public enum BatchJobType {
    /** 批量设期望值：对每台设备调用 A2 的单设备修改逻辑，离线设备照常写入、等上线确认。 */
    SET_DESIRED,
    /** 批量调用服务：对每台设备调用 A1 的单设备下发逻辑，离线设备在截止前等它上线再发。 */
    INVOKE_SERVICE,
    /** 批量轮换密钥：对每台设备调用在线轮换的发起逻辑，离线设备在截止前等它上线再发，结果取轮换记录状态。 */
    ROTATE_SECRET,
    /** 批量升级固件：对每台设备调用单台升级的发起逻辑，离线设备在截止前等它上线再发，结果取升级记录状态。 */
    UPGRADE_FIRMWARE;

    /** 升级任务中可被改写的 UNKNOWN 的原因码：升级结果未知（TIMED_OUT(NO_RESULT)），之后设备上报目标版本可改写为成功。 */
    static final String UPGRADE_REWRITABLE_REASON = "TIMED_OUT";

    /**
     * 圈选设备与逐台预检、调用时所需的权限点：执行身份对设备须持有它，范围拦截器据此过滤。
     * SET_DESIRED / INVOKE_SERVICE / UPGRADE_FIRMWARE 为 {@code device.command}，ROTATE_SECRET 为 {@code device.secret.rotate}。
     */
    public String targetPermission() {
        return switch (this) {
            case SET_DESIRED, INVOKE_SERVICE, UPGRADE_FIRMWARE -> "device.command";
            case ROTATE_SECRET -> "device.secret.rotate";
        };
    }

    /**
     * 是否在开始设备前先批量读在线状态：离线设备只推后重试、不认领、不耗令牌（INVOKE_SERVICE、ROTATE_SECRET、UPGRADE_FIRMWARE）。
     * SET_DESIRED 对离线设备照常写入，不需要。
     */
    public boolean needsOnlineCheck() {
        return switch (this) {
            case SET_DESIRED -> false;
            case INVOKE_SERVICE, ROTATE_SECRET, UPGRADE_FIRMWARE -> true;
        };
    }

    /**
     * 能否对经网关在线的子设备执行（V0.4-D spec 8）：指令与影子经网关下发（SET_DESIRED、INVOKE_SERVICE 为 true）；
     * 凭据轮换与 OTA 本期不支持经网关（ROTATE_SECRET、UPGRADE_FIRMWARE 为 false），这类设备 SKIPPED(SUB_DEVICE_VIA_GATEWAY)。
     */
    public boolean supportsGatewayRoute() {
        return switch (this) {
            case SET_DESIRED, INVOKE_SERVICE -> true;
            case ROTATE_SECRET, UPGRADE_FIRMWARE -> false;
        };
    }

    /**
     * 跟踪期内是否有可被迟到证据改写的 UNKNOWN 设备：INVOKE_SERVICE（指令的 NOT_SENT / TIMED_OUT 是暂定终态）与
     * UPGRADE_FIRMWARE（升级 TIMED_OUT(NO_RESULT) 之后可被目标版本的 inform 改写为成功）为 true。
     * 为 true 时执行器在跟踪期内继续扫描并持有仍有这类设备的终态任务。
     */
    public boolean rewritesUnknown() {
        return switch (this) {
            case INVOKE_SERVICE, UPGRADE_FIRMWARE -> true;
            case SET_DESIRED, ROTATE_SECRET -> false;
        };
    }

    /**
     * 可改写 UNKNOWN 的原因限定：null 表示「除跟踪期收口产生的 NO_RESULT 外都可改写」（INVOKE_SERVICE）；
     * UPGRADE_FIRMWARE 只有原因为 {@code TIMED_OUT} 的可改写（来自取消的 UNKNOWN 永远不会变）。
     * 只在 {@link #rewritesUnknown()} 为 true 时有意义。
     */
    public String rewritableUnknownReason() {
        return switch (this) {
            case UPGRADE_FIRMWARE -> UPGRADE_REWRITABLE_REASON;
            case SET_DESIRED, INVOKE_SERVICE, ROTATE_SECRET -> null;
        };
    }
}
