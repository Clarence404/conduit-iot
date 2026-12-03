package dev.conduit.server.command;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.Data;

import java.time.OffsetDateTime;
import java.util.Set;

/**
 * 设备指令记录（表 device_command，带 tenant_id）：一次对单台设备的服务调用及其下发、回执证据。
 * 状态机见 V0.4-A1 spec 5.3；id 为 {@code c-} + ULID，同时是协议中的 {@code id}。
 * device_key、product_key 为冗余快照，供 transport 与回执匹配；params 为规范化后的参数快照。
 */
@Data
@TableName(value = "device_command", autoResultMap = true)
public class DeviceCommand {
    public static final String PENDING = "PENDING";
    public static final String SENT = "SENT";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String TIMED_OUT = "TIMED_OUT";
    public static final String NOT_SENT = "NOT_SENT";

    /** 全部合法状态。 */
    public static final Set<String> STATUSES = Set.of(PENDING, SENT, SUCCEEDED, FAILED, TIMED_OUT, NOT_SENT);

    @TableId(type = IdType.INPUT)
    private String id;
    private Long tenantId;
    private Long deviceId;
    private String deviceKey;
    private String productKey;
    private String service;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode params;
    private String status;
    private String failureReason;
    private Long createdBy;
    private String createdByName;
    private Boolean impersonated;
    private OffsetDateTime createdAt;
    private OffsetDateTime sentAt;
    private OffsetDateTime finishedAt;
    private OffsetDateTime expiresAt;
    private Integer replyCode;
    private String replyMessage;
    @TableField(typeHandler = JsonNodeTypeHandler.class)
    private JsonNode replyData;
    private Boolean lateReply;
    /** 发起该指令的批量任务 id（V0.4-A3）；单设备下发为 null。执行器宕机恢复时据此补回设备执行记录的指令 id。 */
    private Long batchJobId;
}
