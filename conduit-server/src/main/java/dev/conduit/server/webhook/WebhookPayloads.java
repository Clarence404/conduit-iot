package dev.conduit.server.webhook;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.tenant.system.WebhookDispatchMapper.AlarmSource;
import dev.conduit.server.tenant.system.WebhookDispatchMapper.DeviceSource;
import dev.conduit.server.web.Localized;
import dev.conduit.server.web.Texts;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * 推送报文（V0.7-B spec 第 4 节）。字段只增不改；时刻一律 UTC、毫秒；没有值的字段写 null。
 * {@code message} 按推送创建人的界面语言，其余为固定取值。
 */
@Component
public class WebhookPayloads {

    /** 测试事件名。 */
    public static final String TEST = "test";

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");

    private final ObjectMapper json = new ObjectMapper();
    private final Texts texts;

    public WebhookPayloads(Texts texts) {
        this.texts = texts;
    }

    /** 告警事件的报文。 */
    public String alarm(WebhookDelivery d, AlarmSource s) {
        Localized t = texts.of(s.locale());
        ObjectNode root = head(d.getUid(), d.getEvent(), d.getOccurredAt(), s.tenantCode());
        device(root, s.deviceKey(), s.deviceName(), s.productKey(), s.siteCode(), s.projectCode());
        ObjectNode a = root.putObject("alarm");
        a.put("id", s.alarmId());
        a.put("ruleId", s.ruleId());
        a.put("ruleName", s.ruleName());
        a.put("ruleType", s.ruleType());
        a.put("severity", s.severity());
        a.put("state", state(s));
        a.put("openedAt", time(s.openedAt()));
        a.put("recoveredAt", time(s.recoveredAt()));
        a.put("closedAt", time(s.closedAt()));
        a.put("value", t.stored(s.value()));
        a.put("message", t.stored(s.message()));
        a.put("operator", s.actorName());
        a.put("note", s.note());
        return write(root);
    }

    /** 设备上下线的报文。 */
    public String device(WebhookDelivery d, DeviceSource s) {
        ObjectNode root = head(d.getUid(), d.getEvent(), d.getOccurredAt(), s.tenantCode());
        device(root, s.deviceKey(), s.deviceName(), s.productKey(), s.siteCode(), s.projectCode());
        return write(root);
    }

    /** 测试报文：只有公共字段。 */
    public String test(UUID uid, OffsetDateTime at, String tenantCode) {
        return write(head(uid, TEST, at, tenantCode));
    }

    /** 同告警列表的状态：ACTIVE 活跃、UNACKED 已恢复待确认、CLOSED 已关闭。 */
    private static String state(AlarmSource s) {
        return s.closedAt() != null ? "CLOSED" : "ACTIVE".equals(s.alarmStatus()) ? "ACTIVE" : "UNACKED";
    }

    private ObjectNode head(UUID uid, String event, OffsetDateTime at, String tenant) {
        ObjectNode root = json.createObjectNode();
        root.put("id", uid.toString());
        root.put("event", event);
        root.put("occurredAt", time(at));
        root.put("tenant", tenant);
        return root;
    }

    private static void device(ObjectNode root, String key, String name, String product, String site, String project) {
        root.putObject("device").put("key", key).put("name", name).put("productKey", product).put("siteCode", site)
                .put("projectCode", project);
    }

    private static String time(OffsetDateTime at) {
        return at == null ? null : TIME.format(at.withOffsetSameInstant(java.time.ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS));
    }

    private String write(ObjectNode root) {
        try {
            return json.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
