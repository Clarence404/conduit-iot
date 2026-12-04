package dev.conduit.server.ota;

/**
 * 批量任务发起一次升级的结果（V0.4-C spec 5）：把单台接口中以 409 DEVICE_OFFLINE / 409 ALREADY_AT_VERSION /
 * 503 OTA_DISPATCH_FAILED 表达的情形变成返回值，由批量执行器决定推后重试、跳过或记失败。校验类错误（设备不存在、已退役、
 * 停用、包不存在）仍抛 {@link dev.conduit.server.web.ApiException}，错误码与单台接口相同。
 *
 * @param kind      结果种类
 * @param upgradeId 已建升级 id：{@link Kind#ISSUED} 与 {@link Kind#DISPATCH_FAILED} 时非空，其余为 null
 */
public record UpgradeOutcome(Kind kind, String upgradeId) {

    /** 发起结果种类。 */
    public enum Kind {
        /** 已建 NOTIFIED 升级并写入下行流。 */
        ISSUED,
        /** 设备不在线，未建记录。 */
        OFFLINE,
        /** 设备已上报的版本等于目标版本，未建记录（批量记 SKIPPED）。 */
        ALREADY_AT_VERSION,
        /** 已建记录但写下行流失败，升级已作废（CANCELLED / DISPATCH_FAILED，作废本身失败时由清扫记为超时）。 */
        DISPATCH_FAILED
    }
}
