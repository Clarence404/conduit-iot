package dev.conduit.server.command;

import dev.conduit.server.web.StoredTextSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/** 设备指令接口的请求与响应体。 */
public final class CommandDtos {

    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };

    private CommandDtos() {
    }

    /**
     * 下发请求。
     *
     * @param service 服务标识（产品物模型中的服务）
     * @param params  参数对象；缺省或 null 视为 {}，按服务定义校验
     */
    public record IssueCommandRequest(String service, JsonNode params) {
    }

    /**
     * 指令记录视图。
     *
     * @param serviceName   服务当前的显示名称；服务定义已删除时为 null
     * @param params        下发时的参数快照
     * @param failureReason NOT_SENT / TIMED_OUT 的原因，可空
     * @param createdByName 发起人用户名快照（代入租户时为平台管理员用户名）
     * @param impersonated  是否由代入租户的平台管理员发起
     * @param replyCode     设备回执码，未回执为 null
     * @param lateReply     回执是否在超时或判定未发送之后才到
     */
    public record CommandView(String id, String service, String serviceName, Map<String, Object> params,
                              String status, String failureReason,
                              @JsonSerialize(using = StoredTextSerializer.class) String createdByName, boolean impersonated,
                              Instant createdAt, Instant sentAt, Instant finishedAt, Instant expiresAt,
                              Integer replyCode, String replyMessage, JsonNode replyData, boolean lateReply) {

        /** 由实体构造视图；serviceName 由调用方按当前服务定义给出。 */
        static CommandView of(DeviceCommand c, String serviceName, ObjectMapper json) {
            Map<String, Object> params = c.getParams() == null || c.getParams().isNull()
                    ? Map.of() : json.convertValue(c.getParams(), MAP);
            return new CommandView(c.getId(), c.getService(), serviceName, params, c.getStatus(),
                    c.getFailureReason(), c.getCreatedByName(), Boolean.TRUE.equals(c.getImpersonated()),
                    instant(c.getCreatedAt()), instant(c.getSentAt()), instant(c.getFinishedAt()),
                    instant(c.getExpiresAt()), c.getReplyCode(), c.getReplyMessage(), c.getReplyData(),
                    Boolean.TRUE.equals(c.getLateReply()));
        }

        private static Instant instant(OffsetDateTime t) {
            return t == null ? null : t.toInstant();
        }
    }
}
