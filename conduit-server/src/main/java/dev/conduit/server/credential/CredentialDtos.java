package dev.conduit.server.credential;

import dev.conduit.server.web.StoredTextSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.time.OffsetDateTime;

/**
 * 在线轮换接口的响应对象集合。视图里只有状态与时间，从不包含任何密钥材料（明文、哈希、密文）。
 */
public final class CredentialDtos {

    private CredentialDtos() {
    }

    /**
     * 一次轮换的视图（轮换记录列表、发起与取消的响应）。
     *
     * @param id            轮换 id（{@code r-} + ULID）
     * @param state         PENDING / ACKED / COMPLETED / REJECTED / EXPIRED / CANCELLED / SUPERSEDED
     * @param reason        结束原因码（DISPATCH_FAILED / RESET / RETIRED / DISABLED / NO_ACK / NO_RECONNECT），可为 null
     * @param deviceCode    设备确认里的 code，未确认为 null
     * @param deviceMessage 设备确认里的 message
     * @param createdByName 发起人快照（批量为「用户名（批量 #id）」）
     * @param batchJobId    发起该轮换的批量任务 id，单台发起为 null
     */
    public record RotationView(String id, String state, String reason, Integer deviceCode, String deviceMessage,
                               @JsonSerialize(using = StoredTextSerializer.class) String createdByName, Long batchJobId, OffsetDateTime createdAt,
                               OffsetDateTime ackedAt, OffsetDateTime completedAt, OffsetDateTime expiresAt) {

        /** 由轮换记录构建视图。 */
        public static RotationView of(CredentialRotation r) {
            return new RotationView(r.getId(), r.getState(), r.getReason(), r.getDeviceCode(), r.getDeviceMessage(),
                    r.getCreatedByName(), r.getBatchJobId(), r.getCreatedAt(), r.getAckedAt(), r.getCompletedAt(),
                    r.getExpiresAt());
        }
    }

    /**
     * 设备视图中「进行中的轮换」摘要（PENDING / ACKED），没有时设备视图中为 null。
     *
     * @param id        轮换 id
     * @param state     PENDING 或 ACKED
     * @param expiresAt 有效期截止
     */
    public record ActiveRotationView(String id, String state, OffsetDateTime expiresAt) {
    }
}
