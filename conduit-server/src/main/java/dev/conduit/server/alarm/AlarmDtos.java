package dev.conduit.server.alarm;

import java.time.OffsetDateTime;
import java.util.List;

/** 告警查询与确认接口的视图与请求（V0.5-B spec 4、7）。 */
public final class AlarmDtos {

    private AlarmDtos() {
    }

    /**
     * 告警行视图。
     *
     * @param state          ACTIVE（活跃）、UNACKED（已恢复待确认）、CLOSED（已关闭，已恢复且已确认）
     * @param status         库中状态 ACTIVE / RECOVERED（活跃告警被确认后仍是 ACTIVE，{@code ackedAt} 非空）
     * @param ruleId         规则已删除时为 null（告警保留，规则名称等为开启时的快照）
     * @param canAck         调用者能否确认该告警：enforce 下按设备所在项目 / 站点的 alarm.ack，shadow 下按租户管理员
     */
    public record AlarmView(long id, Long ruleId, String ruleName, String ruleType, String severity, String productKey,
                            String productName, String deviceKey, String deviceName, String siteName, String state,
                            String status, OffsetDateTime openedAt, String openValue, String openMessage,
                            OffsetDateTime recoveredAt, String recoverValue, String recoverReason,
                            OffsetDateTime ackedAt, String ackedByName, String ackNote, OffsetDateTime closedAt,
                            boolean canAck) {
    }

    /** 时间线的一行；系统事件 {@code actorName} 为空。 */
    public record EventView(String kind, OffsetDateTime at, String value, String message, String actorName,
                            String note) {
    }

    /** 通知记录的一行（来自发件箱）：事件 OPENED / RECOVERED / DIGEST，状态 PENDING / SENT / FAILED / MERGED。 */
    public record NotificationView(String event, String status, OffsetDateTime createdAt, OffsetDateTime sentAt,
                                   int attempts, String lastError) {
    }

    /**
     * 告警详情。
     *
     * @param channelConfigured 邮件通知通道是否已配置；未配置时发件箱照写、不发送，界面提示「邮件通道未配置」
     */
    public record AlarmDetail(AlarmView alarm, List<EventView> events, List<NotificationView> notifications,
                              boolean channelConfigured) {
    }

    /** 批量确认请求（经严格读取，未声明的字段 400 UNKNOWN_FIELD）：{@code ids} 1～100 个，{@code note} ≤ 256 个字符。 */
    public record AckRequest(List<Long> ids, String note) {
    }

    /**
     * 批量确认结果。
     *
     * @param acked        本次新确认的告警 id
     * @param alreadyAcked 此前已确认、本次未改动的告警 id
     * @param skipped      不存在或不在调用者 alarm.ack 范围内的告警 id（不区分两者，不泄露存在性）
     */
    public record AckResult(List<Long> acked, List<Long> alreadyAcked, List<Long> skipped) {
    }
}
