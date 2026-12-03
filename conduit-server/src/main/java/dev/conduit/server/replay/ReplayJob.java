package dev.conduit.server.replay;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 遥测重放任务记录（表 telemetry_replay_job，平台级、不带 tenant_id）。
 * 同一时刻最多一条 RUNNING（部分唯一索引保证）；执行者以 lease_owner / lease_until 认领，
 * cursor_id 是已处理到的流条目 id（null 表示从头开始），四项计数每批成功后累加。
 */
@Data
public class ReplayJob {
    private Long id;
    private Long fromMs;
    private Long toMs;
    private ReplayState state;
    private Boolean cancelRequested;
    private String cursorId;
    private Long scanned;
    private Long written;
    private Long skipped;
    private Long rejected;
    private String error;
    private String createdBy;
    private String leaseOwner;
    private OffsetDateTime leaseUntil;
    private OffsetDateTime startedAt;
    private OffsetDateTime finishedAt;

    /**
     * 映射为接口响应。RUNNING 时不带结束时间与错误（即使字段有残留），与内存实现的快照语义一致；
     * 取消请求不改变状态，执行者在批间读到后才改为 CANCELLED。
     */
    ReplayStatus toStatus() {
        boolean done = state != ReplayState.RUNNING;
        return new ReplayStatus(state, fromMs, toMs, millis(startedAt),
                done ? millis(finishedAt) : null,
                scanned, written, skipped, rejected, done ? error : null);
    }

    private static Long millis(OffsetDateTime time) {
        return time == null ? null : time.toInstant().toEpochMilli();
    }
}
