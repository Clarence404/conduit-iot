package dev.conduit.server.ota;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;
import java.util.Set;

/**
 * 单台设备的一次固件升级（表 device_ota_upgrade，带 tenant_id）：从下发通知到设备以新版本 {@code inform} 的状态与证据。
 * id 为 {@code u-} + ULID，同时是协议中的 {@code id} 与下载地址的最后一段。令牌只存 SHA-256（{@link #tokenHash}），
 * 明文只出现在下行通知里。
 * <p>状态：NOTIFIED（已下发，等设备回应）→ IN_PROGRESS（收到进度）→ SUCCEEDED（设备上报版本等于目标）；
 * 或 FAILED（设备报失败）、TIMED_OUT（结果未知，之后上报的目标版本仍可改写为 SUCCEEDED 并置 {@link #lateResult}）、
 * CANCELLED（人工取消、被取代、退役、停用、下发失败）。每台设备同时最多一个 NOTIFIED / IN_PROGRESS（部分唯一索引）。
 * 凡同时改设备行与升级行的操作，一律先锁设备行再改升级行；批量路径为任务行 → 设备行 → 升级行。
 */
@Data
@TableName("device_ota_upgrade")
public class OtaUpgrade {
    public static final String NOTIFIED = "NOTIFIED";
    public static final String IN_PROGRESS = "IN_PROGRESS";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String TIMED_OUT = "TIMED_OUT";
    public static final String CANCELLED = "CANCELLED";

    /** 进行中的状态：令牌有效、包不可删除。 */
    public static final Set<String> ACTIVE_STATES = Set.of(NOTIFIED, IN_PROGRESS);

    /** 被同一设备新发起的升级取代。 */
    public static final String REASON_SUPERSEDED = "SUPERSEDED";
    /** 设备退役时取消。 */
    public static final String REASON_RETIRED = "RETIRED";
    /** 设备停用时取消。 */
    public static final String REASON_DISABLED = "DISABLED";
    /** 下行流写入失败，通知未能下发（数据库只存令牌哈希，平台不能重发同一通知）。 */
    public static final String REASON_DISPATCH_FAILED = "DISPATCH_FAILED";
    /** 确认超时：NOTIFIED 期间设备没有任何进度。 */
    public static final String REASON_NO_ACK = "NO_ACK";
    /** 有效期内设备没有以目标版本 inform。 */
    public static final String REASON_NO_RESULT = "NO_RESULT";

    /** 进度步骤：下载中。 */
    public static final String STEP_DOWNLOADING = "DOWNLOADING";
    /** 进度步骤：校验中。 */
    public static final String STEP_VERIFYING = "VERIFYING";
    /** 进度步骤：安装中。 */
    public static final String STEP_INSTALLING = "INSTALLING";
    /** 进度步骤：设备报失败（升级随之 FAILED）。 */
    public static final String STEP_FAILED = "FAILED";

    @TableId(type = IdType.INPUT)
    private String id;
    private Long tenantId;
    private Long deviceId;
    /** 目标固件包；包删除后为 null（只有升级已结束时才允许删除包）。 */
    private Long packageId;
    /** 发起时设备已上报的版本，未上报为 null。 */
    private String fromVersion;
    private String targetVersion;
    private String state;
    /** 最近一次进度的步骤（DOWNLOADING / VERIFYING / INSTALLING / FAILED）。 */
    private String step;
    /** 最近一次进度的百分比 0～100，不回退。 */
    private Integer percent;
    /** 发起该升级的批量任务 id；单台发起为 null。不加外键，同 device_command。 */
    private Long batchJobId;
    /** 一次性令牌的 SHA-256 小写十六进制；不得记日志、不得出现在视图中。 */
    private String tokenHash;
    private String createdByName;
    private OffsetDateTime createdAt;
    private OffsetDateTime notifiedAt;
    private OffsetDateTime progressAt;
    private OffsetDateTime finishedAt;
    private OffsetDateTime expiresAt;
    private String reason;
    /** 设备报失败时的 code（非 0）。 */
    private Integer deviceCode;
    /** 设备报失败时的 message（≤ 256 字符）。 */
    private String deviceMessage;
    /** TIMED_OUT 被之后上报的目标版本改写为 SUCCEEDED 时为 true。 */
    private Boolean lateResult;
}
