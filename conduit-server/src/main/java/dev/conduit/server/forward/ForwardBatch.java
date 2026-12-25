package dev.conduit.server.forward;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.ToString;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 一批待转发的数据，结束后留作转发记录（表 data_forward_batch）：PENDING / SENT / FAILED / ABANDONED。
 * {@code body} 见 {@link ForwardBody}；送达、放弃或为腾出空间清理后为空。{@code nextAttemptAt} 兼作认领租约与令牌。
 */
@Data
@TableName("data_forward_batch")
public class ForwardBatch {
    public static final String PENDING = "PENDING";
    public static final String SENT = "SENT";
    public static final String FAILED = "FAILED";
    public static final String ABANDONED = "ABANDONED";

    @TableId(type = IdType.AUTO)
    private Long id;
    private UUID uid;
    private Long tenantId;
    private Long forwardId;
    @ToString.Exclude
    private byte[] body;
    private Integer bytes;
    private Integer records;
    private OffsetDateTime firstTs;
    private OffsetDateTime lastTs;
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
