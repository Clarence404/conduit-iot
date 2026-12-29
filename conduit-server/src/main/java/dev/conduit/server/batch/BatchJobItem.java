package dev.conduit.server.batch;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 设备执行记录（表 batch_job_item，带 tenant_id）：任务的每台目标设备一行（V0.4-A3 spec 4.2）。
 * 设备被删除时记录保留：外键只置空 {@code deviceId}，{@code deviceKey} 留作展示。
 * {@code refId} 为指令 id（INVOKE_SERVICE）、影子版本（SET_DESIRED）、轮换 id（ROTATE_SECRET）或升级 id（UPGRADE_FIRMWARE）。
 */
@Data
@TableName("batch_job_item")
public class BatchJobItem {

    /** 原因码：任务取消时尚未开始。 */
    public static final String REASON_CANCELLED = "CANCELLED";
    /** 原因码：任务到期时尚未开始。 */
    public static final String REASON_DEADLINE = "DEADLINE";
    /** 原因码：需在线检查的类型（INVOKE_SERVICE、ROTATE_SECRET、UPGRADE_FIRMWARE）直到截止时间设备仍不在线。 */
    public static final String REASON_OFFLINE_UNTIL_DEADLINE = "OFFLINE_UNTIL_DEADLINE";
    /** 原因码：设备已被删除。 */
    public static final String REASON_DEVICE_DELETED = "DEVICE_DELETED";
    /** 原因码：执行身份对该设备已无该任务类型的目标权限点。 */
    public static final String REASON_PERMISSION_REVOKED = "PERMISSION_REVOKED";
    /** 原因码：设备已退役（V0.4-B）。 */
    public static final String REASON_DEVICE_RETIRED = "DEVICE_RETIRED";
    /** 原因码：ROTATE_SECRET / UPGRADE_FIRMWARE 发起后写下行流（轮换另含清缓存）失败，本次轮换 / 升级已作废。 */
    public static final String REASON_DISPATCH_FAILED = "DISPATCH_FAILED";
    /** 原因码：UPGRADE_FIRMWARE 设备已上报的固件版本等于目标版本，无需升级（V0.4-C）。 */
    public static final String REASON_ALREADY_AT_VERSION = "ALREADY_AT_VERSION";
    /** 原因码：设备已停用。 */
    public static final String REASON_DEVICE_DISABLED = "DEVICE_DISABLED";
    /** 原因码：ROTATE_SECRET / UPGRADE_FIRMWARE 的设备当前经网关在线，本期不支持经网关轮换密钥与升级固件（V0.4-D）。 */
    public static final String REASON_SUB_DEVICE_VIA_GATEWAY = "SUB_DEVICE_VIA_GATEWAY";
    /** 设备只用 HTTP 上报，不能下发（V1.1-A）。 */
    public static final String REASON_DEVICE_HTTP_ONLY = "DEVICE_HTTP_ONLY";

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long jobId;
    private Long tenantId;
    private Long deviceId;
    private String deviceKey;
    /** 执行顺序：按 device_key 排序后的序号，从 1 开始。 */
    private Integer seq;
    private BatchItemState state;
    private String reason;
    /** 原因的补充说明，如设备拒绝时的 code / message。 */
    private String detail;
    private String refId;
    private Integer attempts;
    private OffsetDateTime nextAttemptAt;
    /** SET_DESIRED 写入时设备离线：等上线确认，不占在途名额。 */
    private Boolean waitingOnline;
    private OffsetDateTime startedAt;
    private OffsetDateTime finishedAt;
}
