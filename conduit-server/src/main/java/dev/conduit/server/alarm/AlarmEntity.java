package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 告警（表 alarm，带 tenant_id）。规则名称、类型、级别为开启时的快照，规则删除后 {@code ruleId} 置空而告警保留；
 * 设备删除时随之删除。状态 ACTIVE / RECOVERED，确认是独立标记，已恢复且已确认时写 {@code closedAt}（取两者较晚）。
 * 同一（规则，设备）至多一条 ACTIVE（部分唯一索引）。V0.6-B 起可手工关闭（{@code recoverReason = MANUAL}、写 {@code closedByName}）、
 * 重新打开（回到待确认）与指派（{@code assigneeUserId}）。
 */
@Data
@TableName("alarm")
public class AlarmEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long ruleId;
    private String ruleName;
    private String ruleType;
    private String severity;
    private Long productId;
    private Long deviceId;
    private String status;
    private OffsetDateTime openedAt;
    private String openValue;
    private String openMessage;
    private OffsetDateTime recoveredAt;
    private String recoverValue;
    private String recoverReason;
    private OffsetDateTime ackedAt;
    private String ackedByName;
    private String ackNote;
    private OffsetDateTime closedAt;
    /** 指派人（V0.6-B，app_user.id，同租户由应用保证）；用户删除时置空。 */
    private Long assigneeUserId;
    private OffsetDateTime assignedAt;
    /** 手工关闭的操作人（V0.6-B）；自动关闭（确认 + 恢复）为空，重新打开时清空。 */
    private String closedByName;
    private OffsetDateTime createdAt;
}
