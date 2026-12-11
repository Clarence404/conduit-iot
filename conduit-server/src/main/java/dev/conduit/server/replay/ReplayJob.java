package dev.conduit.server.replay;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.bus.BusLayout;
import lombok.Data;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 遥测重放任务记录（表 telemetry_replay_job，平台级、不带 tenant_id）。
 * 同一时刻最多一条 RUNNING（部分唯一索引保证）；执行者以 lease_owner / lease_until 认领，
 * cursors 是 JSON 对象「流键 → 该流已处理到的条目 id」（V21 起，每批成功后整体写回）；
 * cursor_id 是 V21 之前旧任务的断点（旧单流上的条目 id），只读不再写；四项计数每批成功后累加。
 */
@Data
public class ReplayJob {
    private Long id;
    private Long fromMs;
    private Long toMs;
    private ReplayState state;
    private Boolean cancelRequested;
    private String cursorId;
    /** cursors 列（jsonb）的 JSON 文本。 */
    private String cursors;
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
        Map<String, String> map = cursorMap();
        List<ReplayStatus.StreamRange> streams = new ArrayList<>();
        map.forEach((stream, last) -> streams.add(new ReplayStatus.StreamRange(stream, ReplayService.startId(fromMs), last)));
        return new ReplayStatus(state, fromMs, toMs, millis(startedAt),
                done ? millis(finishedAt) : null,
                scanned, written, skipped, rejected, done ? error : null,
                streams.isEmpty() ? null : streams);
    }

    /**
     * 每条流的断点（流键 → 已处理到的条目 id，保持写入顺序）。旧任务 cursors 为空而 cursor_id 非空时，
     * 视为 {旧单流键 → cursor_id}；cursors 无法解析时按空处理（从头重放，写入幂等）。
     */
    Map<String, String> cursorMap() {
        Map<String, String> map = new LinkedHashMap<>();
        if (cursors != null && !cursors.isBlank()) {
            try {
                map.putAll(JSON.readValue(cursors, new TypeReference<LinkedHashMap<String, String>>() {
                }));
            } catch (Exception e) {
                map.clear();
            }
        }
        if (map.isEmpty() && cursorId != null) {
            map.put(BusLayout.LEGACY_KEY, cursorId);
        }
        return map;
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 把断点表序列化为 jsonb 文本。 */
    static String toJson(Map<String, String> cursors) {
        try {
            return JSON.writeValueAsString(cursors);
        } catch (Exception e) {
            throw new IllegalStateException("无法序列化重放断点", e);
        }
    }

    private static Long millis(OffsetDateTime time) {
        return time == null ? null : time.toInstant().toEpochMilli();
    }
}
