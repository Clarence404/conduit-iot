package dev.conduit.server.shadow;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * 设备影子（表 device_shadow，带 tenant_id，受租户拦截器过滤）：每台设备最多一行，
 * 保存平台期望值文档、版本，以及设备最近一次确认 / 拒绝与下发进度。
 * 版本语义见 V0.4-A2 spec 5.2：version 每次修改期望值 +1；acked_version 只增不减。
 */
@Data
@TableName(value = "device_shadow", autoResultMap = true)
public class DeviceShadow {
    @TableId(type = IdType.INPUT)
    private Long deviceId;
    private Long tenantId;
    /** 属性标识 -> 期望值记录。 */
    @TableField(typeHandler = DesiredMapTypeHandler.class)
    private Map<String, DesiredEntry> desired;
    private Long version;
    private Long ackedVersion;
    private OffsetDateTime ackedAt;
    private Long rejectedVersion;
    private Integer rejectCode;
    private String rejectMessage;
    /** 设备拒绝时指出的出错属性标识（可空）。 */
    private String rejectProperty;
    private OffsetDateTime rejectedAt;
    private Long lastSentVersion;
    private OffsetDateTime lastSentAt;
    private Integer sendAttempts;
    private OffsetDateTime updatedAt;
}
