package dev.conduit.server.credential;

/**
 * 批量任务发起一次轮换的结果（V0.4-B spec 4.6）：把单台接口中以 409 DEVICE_OFFLINE / 503 CREDENTIAL_DISPATCH_FAILED
 * 表达的情形变成返回值，由批量执行器决定推后重试或记失败。校验类错误（设备不存在、已退役、停用）仍抛
 * {@link dev.conduit.server.web.ApiException}，错误码与单台接口相同。
 *
 * @param kind       结果种类
 * @param rotationId 已建轮换 id：{@link Kind#ISSUED} 与 {@link Kind#DISPATCH_FAILED} 时非空，{@link Kind#OFFLINE} 为 null
 */
public record RotationOutcome(Kind kind, String rotationId) {

    /** 发起结果种类。 */
    public enum Kind {
        /** 已建 PENDING 轮换并写入下行流。 */
        ISSUED,
        /** 设备不在线，未建记录。 */
        OFFLINE,
        /** 已建记录但清缓存或写下行流失败，轮换已作废（CANCELLED / DISPATCH_FAILED，作废本身失败时由清扫过期）。 */
        DISPATCH_FAILED
    }
}
