package dev.conduit.server.command;

/**
 * 批量下发一条指令的结果（V0.4-A3 spec 7）：把单设备接口中以 409 / 503 表达的「可重试」与「结果不确定」情形变成返回值，
 * 由批量执行器决定稍后重试或按已建指令继续跟踪。校验类错误（设备不存在、停用、服务不存在、参数不合格）仍以
 * {@link dev.conduit.server.web.ApiException} 抛出，错误码与单设备接口相同。
 *
 * @param kind      结果种类
 * @param commandId 已建指令 id：{@link Kind#ISSUED} 与 {@link Kind#DISPATCH_UNCERTAIN} 时非空，其余为 null
 */
public record IssueOutcome(Kind kind, String commandId) {

    /** 下发结果种类。 */
    public enum Kind {
        /** 已建 PENDING 记录并写入下行流。 */
        ISSUED,
        /** 设备不在线，未建记录（单设备接口为 409 DEVICE_OFFLINE）。 */
        OFFLINE,
        /** 该设备未结束的指令已达上限，未建记录（单设备接口为 409 TOO_MANY_PENDING）。 */
        TOO_MANY_PENDING,
        /** 已建记录但写下行流失败、无法确定是否已写入（单设备接口为 503 COMMAND_DISPATCH_UNCERTAIN）；由清扫转为 TIMED_OUT。 */
        DISPATCH_UNCERTAIN
    }

    static IssueOutcome issued(String commandId) {
        return new IssueOutcome(Kind.ISSUED, commandId);
    }

    static IssueOutcome uncertain(String commandId) {
        return new IssueOutcome(Kind.DISPATCH_UNCERTAIN, commandId);
    }

    static IssueOutcome of(Kind kind) {
        return new IssueOutcome(kind, null);
    }
}
