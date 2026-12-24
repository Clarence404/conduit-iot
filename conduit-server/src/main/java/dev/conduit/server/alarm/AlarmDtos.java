package dev.conduit.server.alarm;

import dev.conduit.server.web.StoredTextSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import java.time.OffsetDateTime;
import java.util.List;

/** 告警查询与确认接口的视图与请求（V0.5-B spec 4、7）。 */
public final class AlarmDtos {

    private AlarmDtos() {
    }

    /**
     * 告警行视图。触发值、开启说明、恢复值与恢复原因是系统写的中文，输出时按请求语言显示（国际化 B）；组件本身仍是库中原文。
     *
     * @param state          ACTIVE（活跃）、UNACKED（已恢复待确认）、CLOSED（已关闭，已恢复且已确认）
     * @param status         库中状态 ACTIVE / RECOVERED（活跃告警被确认后仍是 ACTIVE，{@code ackedAt} 非空）
     * @param ruleId         规则已删除时为 null（告警保留，规则名称等为开启时的快照）
     * @param recoverReason  恢复原因；{@code MANUAL} 表示手工关闭（V0.6-B）
     * @param canAck         调用者能否确认该告警：enforce 下按设备所在项目 / 站点的 alarm.ack，shadow 下按租户管理员；
     *                       同时表示能否指派、关闭、重新打开与评论（V0.6-B）
     * @param assignee       指派人（V0.6-B），未指派为 null
     * @param assignedAt     最近一次指派的时刻，未指派为 null
     * @param closedByName   手工关闭的操作人；自动关闭（确认 + 恢复）与未关闭为 null
     */
    public record AlarmView(long id, Long ruleId, String ruleName, String ruleType, String severity, String productKey,
                            String productName, String deviceKey, String deviceName, String siteName, String state,
                            String status, OffsetDateTime openedAt,
                            @JsonSerialize(using = StoredTextSerializer.class) String openValue,
                            @JsonSerialize(using = StoredTextSerializer.class) String openMessage,
                            OffsetDateTime recoveredAt,
                            @JsonSerialize(using = StoredTextSerializer.class) String recoverValue,
                            @JsonSerialize(using = StoredTextSerializer.class) String recoverReason,
                            OffsetDateTime ackedAt, String ackedByName, String ackNote, OffsetDateTime closedAt,
                            boolean canAck, UserRef assignee, OffsetDateTime assignedAt, String closedByName) {
    }

    /** 用户引用（V0.6-B 指派人）：用户名与显示名（显示名可为空，界面回退到用户名）。 */
    public record UserRef(String username, String displayName) {
    }

    /**
     * 时间线的一行；系统事件 {@code actorName} 为空。V0.6-B 新增 kind：ASSIGNED（{@code value} = 被指派人用户名）、
     * UNASSIGNED（{@code value} = 原指派人用户名）、COMMENT（{@code note} = 评论正文）、REOPENED。
     */
    public record EventView(String kind, OffsetDateTime at,
                            @JsonSerialize(using = StoredTextSerializer.class) String value,
                            @JsonSerialize(using = StoredTextSerializer.class) String message, String actorName,
                            String note) {
    }

    /** 通知记录的一行（来自发件箱）：事件 OPENED / RECOVERED / DIGEST / ASSIGNED（V0.6-B），状态 PENDING / SENT / FAILED / MERGED。 */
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

    /** 评论请求（V0.6-B spec 3.3，经严格读取）：{@code text} 去首尾空白后 1～1000 个字符（按码点计）。 */
    public record CommentRequest(String text) {
    }

    /**
     * 批量处理请求（V0.6-B 手工关闭、重新打开，经严格读取）：{@code ids} 1～100 个，{@code note} 去首尾空白后 1～256 个字符（必填）。
     */
    public record HandleRequest(List<Long> ids, String note) {
    }

    /**
     * 批量处理结果（V0.6-B 指派、关闭、重新打开共用）。
     *
     * @param changed   本次改动的告警 id
     * @param unchanged 无需改动的告警 id（指派人未变；关闭与重新打开恒为空列表）
     * @param skipped   跳过的告警与原因
     */
    public record HandleResult(List<Long> changed, List<Long> unchanged, List<Skipped> skipped) {
    }

    /**
     * 跳过的一条告警。
     *
     * @param reason {@code NOT_FOUND}（不存在或不在调用者 alarm.ack 范围，不区分两者）、{@code CLOSED}（已关闭）、
     *               {@code NOT_CLOSED}（重新打开的告警未关闭）、{@code ASSIGNEE_NO_ACCESS}（被指派人看不到该告警，指派用）
     */
    public record Skipped(long id, String reason) {
    }

    /**
     * 批量指派请求（V0.6-B spec 3.2，经严格读取）：{@code ids} 1～100 个；{@code assignee} 为本租户用户名，null 或空白即取消指派；
     * {@code note} 可选，去首尾空白后 ≤ 256 个字符。
     */
    public record AssignRequest(List<Long> ids, String assignee, String note) {
    }

    /** 计数结果（V0.6-B 我的待处理：指派给我且未关闭的告警数）。 */
    public record CountView(long count) {
    }
}
