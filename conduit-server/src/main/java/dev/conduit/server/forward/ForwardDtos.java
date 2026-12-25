package dev.conduit.server.forward;

import dev.conduit.server.webhook.WebhookDtos.ScopeRequest;
import dev.conduit.server.webhook.WebhookDtos.ScopeView;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 数据转发接口的请求与响应（V0.7-B 第二批）。响应从不含签名密钥、Authorization 与密码的值；签名密钥只在创建与重新生成时出现一次。 */
public final class ForwardDtos {

    private ForwardDtos() {
    }

    /**
     * 新建与修改（整体替换）。与所选方式无关的字段须省略。
     *
     * @param type            HTTP / KAFKA / MQTT，创建后不可改
     * @param url             HTTP 的地址
     * @param authorization   HTTP 请求头 Authorization 的值；省略或 null 保持原值，空串清除
     * @param servers         KAFKA：逗号分隔的 主机:端口；MQTT：一个 主机:端口
     * @param tls             KAFKA、MQTT 是否加密，省略为 true
     * @param mechanism       KAFKA 有账号时必填：PLAIN / SCRAM-SHA-256 / SCRAM-SHA-512
     * @param username        KAFKA、MQTT 的账号，省略或空串为不需要登录
     * @param password        省略或 null 保持原值，空串清除
     * @param productKey      省略为全部产品
     * @param properties      只转发这些测点，须同时给出产品；空或省略为全部
     * @param scope           修改时必填
     * @param expectedVersion 修改时必填
     */
    public record SaveRequest(String name, String type, String url, String authorization, String servers, String topic,
                              Boolean tls, String mechanism, String username, String password, String productKey,
                              List<String> properties, ScopeRequest scope, Integer expectedVersion) {
    }

    /**
     * 转发视图。
     *
     * @param health          DISABLED 停用；ABNORMAL 异常（正在试探）；FAILING 最近一次失败；NORMAL 最近一次成功；UNUSED 还没有发过
     * @param pending         积压的数据条数
     * @param oldestPendingAt 最早一批积压到达平台的时刻
     * @param sent            近 24 小时送达的条数
     * @param failed          近 24 小时失败的条数
     */
    public record ForwardView(long id, String name, String type, String url, boolean hasAuthorization, String servers,
                              String topic, Boolean tls, String mechanism, String username, boolean hasPassword,
                              String productKey, String productName, List<String> properties, ScopeView scope,
                              boolean enabled, String health, String lastError, Integer lastHttpStatus,
                              OffsetDateTime lastResultAt, OffsetDateTime nextProbeAt, long pending,
                              OffsetDateTime oldestPendingAt, long sent, long failed, int version, String createdByName,
                              String updatedByName, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
    }

    /** 创建与重新生成密钥的响应：{@code secret} 只出现这一次，只有 HTTP 有，其他方式为 null。 */
    public record SecretView(ForwardView forward, String secret) {
    }

    /**
     * 一批的转发记录。
     *
     * @param firstTs   这批数据最早的时间
     * @param available 数据还在、可以查看；失败且还在的可以重新发送
     */
    public record BatchView(long id, UUID uid, int records, OffsetDateTime firstTs, OffsetDateTime lastTs, String status,
                            boolean available, int attempts, OffsetDateTime nextAttemptAt, String error,
                            Integer httpStatus, Integer durationMs, OffsetDateTime createdAt, OffsetDateTime finishedAt) {
    }

    /** 单批记录与数据；数据已清理时 {@code records} 为 null。 */
    public record BatchDetail(BatchView batch, @com.fasterxml.jackson.annotation.JsonRawValue String records) {
    }

    /** 一小时的条数。 */
    public record HourView(OffsetDateTime hour, long sent, long failed) {
    }

    /** 重新发送的批数。 */
    public record ResendResult(int count) {
    }
}
