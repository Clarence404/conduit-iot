package dev.conduit.server.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.report.ReportParams.AlarmSummaryParams;
import dev.conduit.server.report.ReportParams.DeviceStatusParams;
import dev.conduit.server.report.ReportParams.TelemetryParams;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 报表类型参数的严格读取（V0.6-C spec 3.1～3.3、9.1）。 */
class ReportParamsTest {

    private final ObjectMapper json = new ObjectMapper();

    private ReportParams read(ReportType type, String body) throws Exception {
        return ReportRequestReader.params(json, type, body == null ? null : json.readTree(body));
    }

    private void invalid(ReportType type, String body, String code, String path) {
        assertThatThrownBy(() -> read(type, body)).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(e.code()).isEqualTo(code);
            if (path != null) {
                assertThat(e.properties()).containsEntry("path", path);
            }
        });
    }

    @Test
    void deviceStatusOnlyEmptyObject() throws Exception {
        assertThat(read(ReportType.DEVICE_STATUS, "{}")).isEqualTo(new DeviceStatusParams());
        assertThat(read(ReportType.DEVICE_STATUS, null)).isEqualTo(new DeviceStatusParams());
        invalid(ReportType.DEVICE_STATUS, "{\"x\":1}", "UNKNOWN_FIELD", null);
        invalid(ReportType.DEVICE_STATUS, "[]", "INVALID_REPORT_PARAMS", "params");
    }

    @Test
    void alarmSummarySeverities() throws Exception {
        assertThat(read(ReportType.ALARM_SUMMARY, "{}")).isEqualTo(new AlarmSummaryParams(Set.of()));
        assertThat(read(ReportType.ALARM_SUMMARY, "{\"severities\":null}")).isEqualTo(new AlarmSummaryParams(Set.of()));
        AlarmSummaryParams p = (AlarmSummaryParams) read(ReportType.ALARM_SUMMARY,
                "{\"severities\":[\"MINOR\",\"CRITICAL\",\"MINOR\"]}");
        assertThat(p.severities()).containsExactlyInAnyOrder(Severity.CRITICAL, Severity.MINOR);
        assertThat(p.toJson(json).toString()).isEqualTo("{\"severities\":[\"CRITICAL\",\"MINOR\"]}");
        invalid(ReportType.ALARM_SUMMARY, "{\"severities\":[\"FATAL\"]}", "INVALID_REPORT_PARAMS", "params.severities[0]");
        // null 元素与非字符串元素：AlarmQuery 的 Set.copyOf 遇 null 会 NPE，必须在这里拦住
        invalid(ReportType.ALARM_SUMMARY, "{\"severities\":[\"MAJOR\",null]}", "INVALID_REPORT_PARAMS", "params.severities[1]");
        invalid(ReportType.ALARM_SUMMARY, "{\"severities\":[1]}", "INVALID_REPORT_PARAMS", "params.severities[0]");
        invalid(ReportType.ALARM_SUMMARY, "{\"severities\":\"MAJOR\"}", "INVALID_REPORT_PARAMS", "params.severities");
        invalid(ReportType.ALARM_SUMMARY, "{\"severity\":[\"MAJOR\"]}", "UNKNOWN_FIELD", null);
    }

    @Test
    void telemetryLimits() throws Exception {
        TelemetryParams ok = (TelemetryParams) read(ReportType.TELEMETRY,
                "{\"productKey\":\"pk\",\"deviceKeys\":[\"d1\",\"d2\"],\"properties\":[\"pac\"]}");
        assertThat(ok).isEqualTo(new TelemetryParams("pk", List.of("d1", "d2"), List.of("pac")));
        invalid(ReportType.TELEMETRY, "{\"deviceKeys\":[\"d1\"],\"properties\":[\"p\"]}", "INVALID_REPORT_PARAMS",
                "params.productKey");
        invalid(ReportType.TELEMETRY, "{\"productKey\":\"pk\",\"deviceKeys\":%s,\"properties\":[\"p\"]}"
                .formatted(strings("d", 21)), "INVALID_REPORT_PARAMS", "params.deviceKeys");
        invalid(ReportType.TELEMETRY, "{\"productKey\":\"pk\",\"deviceKeys\":[\"d1\"],\"properties\":%s}"
                .formatted(strings("p", 9)), "INVALID_REPORT_PARAMS", "params.properties");
        invalid(ReportType.TELEMETRY, "{\"productKey\":\"pk\",\"deviceKeys\":[],\"properties\":[\"p\"]}",
                "INVALID_REPORT_PARAMS", "params.deviceKeys");
        invalid(ReportType.TELEMETRY, "{\"productKey\":\"pk\",\"deviceKeys\":[\"d1\",\"d1\"],\"properties\":[\"p\"]}",
                "INVALID_REPORT_PARAMS", "params.deviceKeys[1]");
        invalid(ReportType.TELEMETRY, "{\"productKey\":\"pk\",\"deviceKeys\":[\"d1\"],\"properties\":[null]}",
                "INVALID_REPORT_PARAMS", "params.properties[0]");
        invalid(ReportType.TELEMETRY, "{\"productKey\":\"pk\",\"deviceKeys\":[\"d1\"],\"properties\":[\"p\"],\"bucket\":\"1h\"}",
                "UNKNOWN_FIELD", null);
    }

    @Test
    void unknownFieldsCheckedBeforeValues() {
        // 未知字段先于取值错误报出（spec 9.1 校验顺序第 1 步）
        invalid(ReportType.TELEMETRY, "{\"deviceKeys\":[],\"extra\":1}", "UNKNOWN_FIELD", null);
        ReportRequestReader.checkParamFields(ReportType.ALARM_SUMMARY, json.createObjectNode().put("severities", "x"));
    }

    private static String strings(String prefix, int n) {
        return IntStream.rangeClosed(1, n).mapToObj(i -> "\"" + prefix + i + "\"").collect(Collectors.joining(",", "[", "]"));
    }
}
