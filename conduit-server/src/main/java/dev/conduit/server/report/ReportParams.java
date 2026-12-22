package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.alarm.Severity;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * 按报表类型严格读取后的参数（V0.6-C spec 3.1～3.3），由 {@link ReportRequestReader#params} 构造；
 * 存库时经 {@link #toJson} 写回规范化的 JSON（字段顺序固定、去重）。
 */
public sealed interface ReportParams {

    /** 规范化的参数 JSON，写入 {@code report_schedule.params}。 */
    JsonNode toJson(ObjectMapper json);

    /**
     * 告警汇总参数。
     *
     * @param severities 级别子集；空 = 全部级别。不含 null（{@code AlarmQuery} 的 {@code Set.copyOf} 遇 null 会抛 NPE）
     */
    record AlarmSummaryParams(Set<Severity> severities) implements ReportParams {
        public AlarmSummaryParams {
            severities = severities.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(severities));
        }

        /** 空集合写成 {@code {}}；否则按级别定义顺序写出 {@code severities}。 */
        @Override
        public JsonNode toJson(ObjectMapper json) {
            ObjectNode root = json.createObjectNode();
            if (!severities.isEmpty()) {
                ArrayNode arr = root.putArray("severities");
                EnumSet.copyOf(severities).forEach(s -> arr.add(s.name()));
            }
            return root;
        }
    }

    /** 设备状态参数：没有字段，只收 {@code {}}。 */
    record DeviceStatusParams() implements ReportParams {
        @Override
        public JsonNode toJson(ObjectMapper json) {
            return json.createObjectNode();
        }
    }

    /**
     * 遥测参数。
     *
     * @param productKey 产品 Key
     * @param deviceKeys 设备 Key，1～20 个、不重复，按配置顺序
     * @param properties 测点标识，1～8 个、不重复
     */
    record TelemetryParams(String productKey, List<String> deviceKeys, List<String> properties) implements ReportParams {
        public TelemetryParams {
            deviceKeys = List.copyOf(deviceKeys);
            properties = List.copyOf(properties);
        }

        @Override
        public JsonNode toJson(ObjectMapper json) {
            ObjectNode root = json.createObjectNode();
            root.put("productKey", productKey);
            deviceKeys.forEach(root.putArray("deviceKeys")::add);
            properties.forEach(root.putArray("properties")::add);
            return root;
        }
    }
}
