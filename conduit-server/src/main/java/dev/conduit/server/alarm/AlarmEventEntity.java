package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 告警时间线的一行（表 alarm_event）：OPENED / RECOVERED / ACKNOWLEDGED / CLOSED / NOTE，V0.6-B 增加 ASSIGNED / UNASSIGNED /
 * COMMENT / REOPENED；系统事件 {@code actorName} 为空。{@code note} ≤ 1000 字符（评论正文）。
 */
@Data
@TableName("alarm_event")
public class AlarmEventEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long alarmId;
    private String kind;
    /** 事件时刻（数据时间或操作时刻）。 */
    private OffsetDateTime at;
    private String value;
    private String message;
    private String actorName;
    private String note;
}
