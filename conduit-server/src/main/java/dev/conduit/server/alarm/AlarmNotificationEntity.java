package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 通知发件箱的一行（表 alarm_notification）。运行时只写 PENDING，发送器认领发送；
 * event 为 OPENED / RECOVERED / DIGEST（合并邮件），status 为 PENDING / SENT / FAILED / MERGED。
 */
@Data
@TableName("alarm_notification")
public class AlarmNotificationEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long alarmId;
    private Long ruleId;
    private Long deviceId;
    private String event;
    private String status;
    private Integer attempts;
    private OffsetDateTime nextAttemptAt;
    private OffsetDateTime createdAt;
    private OffsetDateTime sentAt;
    private String lastError;
}
