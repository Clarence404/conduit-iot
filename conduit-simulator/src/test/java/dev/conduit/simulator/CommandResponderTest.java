package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link CommandResponder} 对各服务的回执、状态变化、去重、过期与非法载荷的处理。 */
class CommandResponderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long NOW = 1_764_000_000_000L;

    private final Clock clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
    private final CommandResponder responder = new CommandResponder(clock, new Random(1));
    private final DeviceOverrides state = new DeviceOverrides(100.0);

    private static byte[] command(String id, String service, String params, long expiresAt) {
        return ("{\"id\":\"%s\",\"service\":\"%s\",\"params\":%s,\"ts\":%d,\"expiresAt\":%d}"
                .formatted(id, service, params, NOW, expiresAt)).getBytes(StandardCharsets.UTF_8);
    }

    private JsonNode handle(String product, String id, String service, String params) throws Exception {
        Optional<byte[]> reply = responder.handle(product, command(id, service, params, NOW + 10_000), state);
        assertThat(reply).isPresent();
        return JSON.readTree(reply.get());
    }

    @Test
    void setValveChangesStateAndRepliesWithNewState() throws Exception {
        JsonNode reply = handle("智能水表", "c-1", "setValve", "{\"open\":false}");

        assertThat(reply.get("id").asText()).isEqualTo("c-1");
        assertThat(reply.get("code").asInt()).isZero();
        assertThat(reply.get("data").get("valve").asText()).isEqualTo("closed");
        assertThat(state.valveOpen()).isFalse();

        JsonNode reopen = handle("智能水表", "c-2", "setValve", "{\"open\":true}");
        assertThat(reopen.get("data").get("valve").asText()).isEqualTo("open");
        assertThat(state.valveOpen()).isTrue();
    }

    @Test
    void setPowerLimitChangesStateAndRepliesWithPercent() throws Exception {
        JsonNode reply = handle("光伏逆变器", "c-1", "setPowerLimit", "{\"percent\":60}");

        assertThat(reply.get("code").asInt()).isZero();
        assertThat(reply.get("data").get("percent").asInt()).isEqualTo(60);
        assertThat(state.powerLimitPercent()).isEqualTo(60);
    }

    @Test
    void selfTestFailsWithCode2() throws Exception {
        JsonNode reply = handle("智能水表", "c-1", "selfTest", "{}");

        assertThat(reply.get("code").asInt()).isEqualTo(2);
        assertThat(reply.get("message").asText()).isEqualTo("自检未通过（演示）");
    }

    @Test
    void diagnoseIsNeverAnswered() {
        assertThat(responder.handle("光伏逆变器", command("c-1", "diagnose", "{}", NOW + 10_000), state)).isEmpty();
    }

    @Test
    void otherServicesSucceed() throws Exception {
        assertThat(handle("智能水表", "c-1", "reboot", "{}").get("code").asInt()).isZero();
    }

    @Test
    void duplicateIdReturnsCachedReplyWithoutChangingState() throws Exception {
        JsonNode first = handle("智能水表", "c-1", "setValve", "{\"open\":false}");
        state.setValveOpen(true);

        JsonNode second = handle("智能水表", "c-1", "setValve", "{\"open\":false}");

        assertThat(second).isEqualTo(first);
        assertThat(state.valveOpen()).isTrue();
    }

    @Test
    void duplicateOfUnansweredCommandStaysUnanswered() {
        byte[] payload = command("c-1", "diagnose", "{}", NOW + 10_000);
        assertThat(responder.handle("光伏逆变器", payload, state)).isEmpty();
        assertThat(responder.handle("光伏逆变器", payload, state)).isEmpty();
    }

    @Test
    void expiredCommandRepliesMinusOneAndKeepsState() throws Exception {
        Optional<byte[]> reply = responder.handle("智能水表",
                command("c-1", "setValve", "{\"open\":false}", NOW - 1), state);

        assertThat(JSON.readTree(reply.orElseThrow()).get("code").asInt()).isEqualTo(-1);
        assertThat(state.valveOpen()).isTrue();
    }

    @Test
    void cacheKeepsOnlyTheLast1000Ids() throws Exception {
        handle("智能水表", "c-first", "setValve", "{\"open\":false}");
        for (int i = 0; i < 1000; i++) {
            handle("智能水表", "c-fill-" + i, "reboot", "{}");
        }
        state.setValveOpen(true);

        // c-first 已被淘汰：再次收到会被当作新指令重新执行
        handle("智能水表", "c-first", "setValve", "{\"open\":false}");
        assertThat(state.valveOpen()).isFalse();
    }

    @Test
    void garbagePayloadIsIgnored() {
        assertThat(responder.handle("智能水表", "not json".getBytes(StandardCharsets.UTF_8), state)).isEmpty();
        assertThat(responder.handle("智能水表", "{\"service\":\"x\"}".getBytes(StandardCharsets.UTF_8), state))
                .isEmpty();
        assertThat(responder.handle("智能水表", "[]".getBytes(StandardCharsets.UTF_8), state)).isEmpty();
    }
}
