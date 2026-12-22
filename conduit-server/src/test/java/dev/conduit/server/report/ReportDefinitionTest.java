package dev.conduit.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.report.ReportDefinition.ScopeSnapshot;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 报表定义快照的 JSON 往返（V0.6-C spec 5.1）。 */
class ReportDefinitionTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void roundTripSite() throws Exception {
        ReportDefinition d = new ReportDefinition("光伏周报", ReportType.TELEMETRY,
                json.readTree("{\"productKey\":\"pk\",\"properties\":[\"p\"]}"),
                new ScopeSnapshot("SITE", 7L, "s-1", "一号站"), "Europe/Berlin", ReportFrequency.WEEKLY);
        JsonNode node = d.toJson(json);
        assertThat(node.path("scope").path("id").asLong()).isEqualTo(7);
        assertThat(node.path("type").asText()).isEqualTo("TELEMETRY");
        assertThat(node.path("frequency").asText()).isEqualTo("WEEKLY");
        assertThat(ReportDefinition.fromJson(json, json.readTree(node.toString()))).isEqualTo(d);
    }

    @Test
    void tenantScopeWritesNulls() {
        ReportDefinition d = new ReportDefinition("日报", ReportType.DEVICE_STATUS, json.createObjectNode(),
                ScopeSnapshot.tenant(), "Asia/Shanghai", ReportFrequency.DAILY);
        JsonNode scope = d.toJson(json).path("scope");
        assertThat(scope.path("type").asText()).isEqualTo("TENANT");
        assertThat(scope.has("id") && scope.get("id").isNull()).isTrue();
        assertThat(scope.get("code").isNull()).isTrue();
        assertThat(scope.get("name").isNull()).isTrue();
        assertThat(ReportDefinition.fromJson(json, d.toJson(json))).isEqualTo(d);
    }

    @Test
    void missingTimezoneRejected() throws Exception {
        assertThatThrownBy(() -> ReportDefinition.fromJson(json, json.readTree(
                "{\"name\":\"x\",\"type\":\"DEVICE_STATUS\",\"scope\":{\"type\":\"TENANT\"},\"frequency\":\"DAILY\"}")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("timezone");
    }

    @Test
    void missingTypeRejected() throws Exception {
        assertThatThrownBy(() -> ReportDefinition.fromJson(json,
                json.readTree("{\"name\":\"x\",\"scope\":{\"type\":\"TENANT\"},\"frequency\":\"DAILY\"}")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
