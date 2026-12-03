package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link ShadowResponder} 的版本规则、原子应用、拒绝，以及期望值对读数的影响。 */
class ShadowResponderTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ShadowResponder responder = new ShadowResponder(new Random(1));
    private final DeviceOverrides state = new DeviceOverrides(100.0);

    private static byte[] doc(long version, String desiredJson) {
        return ("{\"version\":%d,\"desired\":%s,\"ts\":1}".formatted(version, desiredJson))
                .getBytes(StandardCharsets.UTF_8);
    }

    private JsonNode handle(long version, String desired) throws Exception {
        Optional<byte[]> out = responder.handle(doc(version, desired), state);
        assertThat(out).isPresent();
        return JSON.readTree(out.get());
    }

    @Test
    void appliesNewerVersionAndAcks() throws Exception {
        JsonNode ack = handle(3, "{\"valve\":0,\"powerLimit\":60,\"alarmThreshold\":85.5}");

        assertThat(ack.get("method").asText()).isEqualTo("ack");
        assertThat(ack.get("version").asLong()).isEqualTo(3);
        assertThat(ack.get("code").asInt()).isZero();
        assertThat(state.valveOpen()).isFalse();
        assertThat(state.powerLimitPercent()).isEqualTo(60);
        assertThat(state.alarmThreshold()).isEqualTo(85.5);
        assertThat(responder.lastVersion()).isEqualTo(3);
    }

    @Test
    void olderOrEqualVersionReplaysLastResponse() throws Exception {
        handle(5, "{\"powerLimit\":70}");
        state.setPowerLimitPercent(20);

        JsonNode again = handle(5, "{\"powerLimit\":70}");
        JsonNode older = handle(4, "{\"powerLimit\":10}");

        assertThat(again.get("version").asLong()).isEqualTo(5);
        assertThat(older.get("version").asLong()).isEqualTo(5);
        assertThat(older.get("code").asInt()).isZero();
        // 重放不重新应用
        assertThat(state.powerLimitPercent()).isEqualTo(20);
    }

    @Test
    void olderOrEqualVersionReplaysLastRejection() throws Exception {
        JsonNode reject = handle(2, "{\"powerLimit\":5}");
        JsonNode replay = handle(2, "{\"powerLimit\":5}");

        assertThat(reject.get("code").asInt()).isEqualTo(3);
        assertThat(replay).isEqualTo(reject);
        assertThat(handle(1, "{\"powerLimit\":50}")).isEqualTo(reject);
    }

    @Test
    void powerLimitBelow10Rejected() throws Exception {
        JsonNode reject = handle(7, "{\"valve\":0,\"powerLimit\":9,\"alarmThreshold\":70.0}");

        assertThat(reject.get("method").asText()).isEqualTo("ack");
        assertThat(reject.get("version").asLong()).isEqualTo(7);
        assertThat(reject.get("code").asInt()).isEqualTo(3);
        assertThat(reject.get("message").asText()).isEqualTo("低于设备最小限值");
        assertThat(reject.get("property").asText()).isEqualTo("powerLimit");
        // 原子：同一文档里的其他属性也不应用
        assertThat(state.valveOpen()).isTrue();
        assertThat(state.powerLimitPercent()).isEqualTo(100);
        assertThat(state.alarmThreshold()).isNull();
        // 被拒绝的版本也算已响应，之后的新版本仍可应用
        assertThat(responder.lastVersion()).isEqualTo(7);
        assertThat(handle(8, "{\"powerLimit\":10}").get("code").asInt()).isZero();
    }

    @Test
    void missingKeyKeepsCurrentValue() throws Exception {
        handle(1, "{\"powerLimit\":40}");
        handle(2, "{}");

        assertThat(state.powerLimitPercent()).isEqualTo(40);
    }

    @Test
    void malformedPayloadIgnored() {
        assertThat(responder.handle("not json".getBytes(StandardCharsets.UTF_8), state)).isEmpty();
        assertThat(responder.handle("{\"desired\":{}}".getBytes(StandardCharsets.UTF_8), state)).isEmpty();
    }

    @Test
    void sendsGetOnConnect() throws Exception {
        JsonNode get = JSON.readTree(ShadowResponder.getRequest());

        assertThat(get.get("method").asText()).isEqualTo("get");
        assertThat(responder.replyDelayMillis()).isBetween(200L, 800L);
    }

    @Test
    void valveClosedZeroesFlow() throws Exception {
        handle(1, "{\"valve\":0}");
        Map<String, Object> base = new LinkedHashMap<>(Map.of("flow", 3.5, "valve", 1L));

        Map<String, Object> reading = state.wrap((ts, s) -> base, DeviceOverrides.WATER_METER).next(0, 10);

        assertThat(reading.get("flow")).isEqualTo(0.0);
        assertThat(reading.get("valve")).isEqualTo(0L);
    }

    @Test
    void powerLimitCapsPacAndIsReported() throws Exception {
        handle(1, "{\"powerLimit\":60}");
        Map<String, Object> base = new LinkedHashMap<>(Map.of("pac", 90.0, "powerLimit", 5L));

        Map<String, Object> reading = state.wrap((ts, s) -> base, DeviceOverrides.INVERTER).next(0, 10);

        assertThat((Double) reading.get("pac")).isEqualTo(60.0);
        assertThat(reading.get("powerLimit")).isEqualTo(60L);
    }

    @Test
    void alarmThresholdDrivesOverTemp() throws Exception {
        handle(1, "{\"alarmThreshold\":80.5}");
        Map<String, Object> hot = new LinkedHashMap<>(Map.of("oilTemp", 81.0, "overTemp", false, "alarmThreshold", 1.0));
        Map<String, Object> cool = new LinkedHashMap<>(Map.of("oilTemp", 70.0, "overTemp", true));

        Map<String, Object> r1 = state.wrap((ts, s) -> hot, DeviceOverrides.TEMP_CONTROLLER).next(0, 10);
        Map<String, Object> r2 = state.wrap((ts, s) -> cool, DeviceOverrides.TEMP_CONTROLLER).next(0, 10);

        assertThat(r1.get("overTemp")).isEqualTo(true);
        assertThat(r1.get("alarmThreshold")).isEqualTo(80.5);
        assertThat(r2.get("overTemp")).isEqualTo(false);
    }

    @Test
    void serviceCallChangesValueWithoutChangingAppliedVersion() throws Exception {
        handle(4, "{\"powerLimit\":60}");
        state.setPowerLimitPercent(30);

        assertThat(responder.lastVersion()).isEqualTo(4);
        assertThat(state.powerLimitPercent()).isEqualTo(30);
        // 重新下发（新版本、同内容）恢复期望值
        handle(5, "{\"powerLimit\":60}");
        assertThat(state.powerLimitPercent()).isEqualTo(60);
    }
}
