package dev.conduit.server.webhook;

import dev.conduit.server.web.PageView;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 数据推送接口的请求与响应（V0.7-B）。响应从不含签名密钥与 Authorization 的值；签名密钥只在创建与重新生成时出现一次。 */
public final class WebhookDtos {

    private WebhookDtos() {
    }

    /** 范围：{@code type} 为 TENANT / PROJECT / SITE，项目与站点至多给一个编码（同仪表盘）。 */
    public record ScopeRequest(String type, String projectCode, String siteCode) {
    }

    /**
     * 新建与修改（整体替换）。
     *
     * @param onAlarm         告警开启与恢复
     * @param onHandling      告警确认、关闭、重新打开
     * @param onPresence      设备上下线
     * @param severities      只推这些级别；空或省略 = 全部
     * @param scope           修改时必填
     * @param authorization   请求头 Authorization 的值；省略或 null 保持原值，空串清除
     * @param expectedVersion 修改时必填
     */
    public record SaveRequest(String name, String url, Boolean onAlarm, Boolean onHandling, Boolean onPresence,
                              List<String> severities, ScopeRequest scope, String authorization,
                              Integer expectedVersion) {
    }

    /** 范围视图。 */
    public record ScopeView(String type, String code, String name) {
    }

    /**
     * 推送视图。
     *
     * @param health     DISABLED 停用；ABNORMAL 异常（正在试探）；FAILING 最近一次失败；NORMAL 最近一次成功；UNUSED 还没有发过
     * @param lastError  最近一次失败的类别
     * @param pending    待发送条数
     * @param failed     失败条数（保留期内）
     */
    public record WebhookView(long id, String name, String url, boolean onAlarm, boolean onHandling, boolean onPresence,
                              List<String> severities, ScopeView scope, boolean enabled, boolean hasAuthorization,
                              String health, String lastError, Integer lastHttpStatus, OffsetDateTime lastResultAt,
                              OffsetDateTime nextProbeAt, long pending, long failed, int version, String createdByName,
                              String updatedByName, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    /** 创建与重新生成密钥的响应：{@code secret} 只出现这一次。 */
    public record SecretView(WebhookView webhook, String secret) {
    }

    /** 测试结果。 */
    public record TestResult(boolean ok, Integer httpStatus, String error, int durationMs) {
    }

    /** 推送记录。{@code subject} 为设备 Key，设备已删除时为 null。 */
    public record DeliveryView(long id, UUID uid, String event, String subject, OffsetDateTime occurredAt, String status,
                               int attempts, OffsetDateTime nextAttemptAt, String error, Integer httpStatus,
                               Integer durationMs, OffsetDateTime createdAt, OffsetDateTime finishedAt) {
    }

    /** 单条记录，带发出的报文（尚未生成时为 null）。 */
    public record DeliveryDetail(DeliveryView delivery, String body) {
    }

    /** 重新发送的条数。 */
    public record ResendResult(int count) {
    }

    /** 推送记录分页。 */
    public static PageView<DeliveryView> page(List<DeliveryView> items, long total, int page, int size) {
        return new PageView<>(items, total, page, size);
    }
}
