package dev.conduit.common.bus;

import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link RedisStreamMessageBus#rawDeadFields} 单元测试：原始消息直接写死信时的字段组装与 payload 截断。 */
class RawDeadFieldsTest {

    private static RawMessage raw(byte[] payload) {
        return new RawMessage("gwpk", "gw-0001", MessageType.PROPERTY, payload, 42L,
                Map.of("topic", "conduit/gwpk/gw-0001/up/sub/property"));
    }

    @Test
    void keepsSmallPayloadAndAddsStandardFields() {
        Map<String, String> fields = RedisStreamMessageBus.rawDeadFields(raw("{\"a\":1}".getBytes()),
                "INVALID_GATEWAY_BATCH", Map.of("detail", "TOO_MANY_ENTRIES", "reason", "spoofed"), 99L);

        assertThat(fields).containsEntry("dk", "gw-0001").containsEntry("pk", "gwpk")
                .containsEntry("attr.topic", "conduit/gwpk/gw-0001/up/sub/property")
                .containsEntry("detail", "TOO_MANY_ENTRIES")
                .containsEntry("reason", "INVALID_GATEWAY_BATCH")
                .containsEntry("failedAt", "99")
                .containsEntry("payloadBytes", "7")
                .containsEntry("payloadTruncated", "false");
        assertThat(Base64.getDecoder().decode(fields.get("payload"))).isEqualTo("{\"a\":1}".getBytes());
    }

    @Test
    void truncatesPayloadTo4KiB() {
        byte[] big = new byte[300 * 1024];
        Arrays.fill(big, (byte) 'x');

        Map<String, String> fields = RedisStreamMessageBus.rawDeadFields(raw(big), "INVALID_GATEWAY_BATCH",
                Map.of(), 1L);

        assertThat(Base64.getDecoder().decode(fields.get("payload"))).hasSize(4096);
        assertThat(fields).containsEntry("payloadBytes", Integer.toString(300 * 1024))
                .containsEntry("payloadTruncated", "true");
    }
}
