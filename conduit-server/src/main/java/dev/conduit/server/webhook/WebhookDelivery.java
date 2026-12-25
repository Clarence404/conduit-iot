package dev.conduit.server.webhook;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 一条推送记录（表 webhook_delivery，V0.7-B）：PENDING / SENT / FAILED / ABANDONED。{@code uid} 是报文里的编号，重试与重新发送不变；
 * {@code nextAttemptAt} 兼作认领租约与令牌；{@code body} 首次发送前生成，之后不变。
 */
@Data
@TableName("webhook_delivery")
public class WebhookDelivery {
    public static final String PENDING = "PENDING";
    public static final String SENT = "SENT";
    public static final String FAILED = "FAILED";
    public static final String ABANDONED = "ABANDONED";

    @TableId(type = IdType.AUTO)
    private Long id;
    private UUID uid;
    private Long tenantId;
    private Long webhookId;
    private String event;
    private Long alarmEventId;
    private Long deviceId;
    private String orderKey;
    private OffsetDateTime occurredAt;
    @ToString.Exclude
    private String body;
    private String status;
    private Integer attempts;
    private OffsetDateTime nextAttemptAt;
    private OffsetDateTime lastAttemptAt;
    private OffsetDateTime expiresAt;
    private String error;
    private Integer httpStatus;
    private Integer durationMs;
    private OffsetDateTime createdAt;
    private OffsetDateTime finishedAt;
}
