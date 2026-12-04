package dev.conduit.server.credential;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;
import java.util.Set;

/**
 * 设备密钥轮换记录（表 device_credential_rotation，带 tenant_id）：一次在线轮换从下发到完成或结束的状态与证据。
 * id 为 {@code r-} + ULID，同时是协议中的 {@code id}，也写在设备行的 pending_rotation_id 上。
 * <p>状态：PENDING（已下发，等设备确认）→ ACKED（设备已保存）→ COMPLETED（设备用新密钥连上，鉴权时提升）；
 * 或 REJECTED、EXPIRED、CANCELLED、SUPERSEDED。COMPLETED 与后四种为终态，终态时设备行上的待生效密钥已清空
 * （SUPERSEDED 的待生效密钥被新轮换的值覆盖）。每台设备同时最多一个 PENDING / ACKED（部分唯一索引保证）。
 * 凡同时改设备行与轮换行的操作，一律先锁设备行再改轮换行。
 */
@Data
@TableName("device_credential_rotation")
public class CredentialRotation {
    public static final String PENDING = "PENDING";
    public static final String ACKED = "ACKED";
    public static final String COMPLETED = "COMPLETED";
    public static final String REJECTED = "REJECTED";
    public static final String EXPIRED = "EXPIRED";
    public static final String CANCELLED = "CANCELLED";
    public static final String SUPERSEDED = "SUPERSEDED";

    /** 进行中的状态：设备行上有对应的待生效密钥。 */
    public static final Set<String> ACTIVE_STATES = Set.of(PENDING, ACKED);
    /** 终态。 */
    public static final Set<String> TERMINAL_STATES = Set.of(COMPLETED, REJECTED, EXPIRED, CANCELLED, SUPERSEDED);

    /** 下行流写入失败，轮换未能下发。 */
    public static final String REASON_DISPATCH_FAILED = "DISPATCH_FAILED";
    /** 重置密钥时取消。 */
    public static final String REASON_RESET = "RESET";
    /** 设备退役时取消。 */
    public static final String REASON_RETIRED = "RETIRED";
    /** 设备停用时取消。 */
    public static final String REASON_DISABLED = "DISABLED";
    /** 确认超时（PENDING 期间设备未确认）。 */
    public static final String REASON_NO_ACK = "NO_ACK";
    /** 有效期内设备没有用新密钥连上。 */
    public static final String REASON_NO_RECONNECT = "NO_RECONNECT";

    @TableId(type = IdType.INPUT)
    private String id;
    private Long tenantId;
    private Long deviceId;
    private String state;
    /** 发起该轮换的批量任务 id；单台发起为 null。不加外键，同 device_command。 */
    private Long batchJobId;
    private String createdByName;
    private OffsetDateTime createdAt;
    private OffsetDateTime ackedAt;
    private OffsetDateTime completedAt;
    private OffsetDateTime expiresAt;
    private String reason;
    /** 设备确认里的 code（0 成功，非 0 拒绝）。 */
    private Integer deviceCode;
    /** 设备确认里的 message（≤ 256 字符）。 */
    private String deviceMessage;
}
