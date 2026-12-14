package dev.conduit.transport.mqtt;

import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link GatewayBatchSplitter} 单元测试：网关批量报文按子设备拆分（只拆外层，不解析物模型），
 * 以及整条报文不合格时的拒绝原因。
 */
class GatewayBatchSplitterTest {

    static final long NOW = 1_760_400_000_123L;

    private static ParsedTopic topic(MessageType type) {
        return new ParsedTopic("gwpk", "gw-0001", type, true);
    }

    private static GatewayBatchSplitter.SplitResult split(MessageType type, String json) {
        return GatewayBatchSplitter.split(topic(type), json.getBytes(StandardCharsets.UTF_8), NOW);
    }

    private static String text(RawMessage m) {
        return new String(m.payload(), StandardCharsets.UTF_8);
    }

    @Test
    void splitsPropertyBatchPerDevice() {
        var result = split(MessageType.PROPERTY, """
                {"id":"b-1","devices":[
                  {"deviceKey":"meter-001","ts":1760400000000,"params":{"Ua":220.10,"Ia":0}},
                  {"deviceKey":"meter-002","ts":1760400000000,"params":{"Ua":219.9}},
                  {"ts":1760400001000,"deviceKey":"meter-001","params":{"Ua":221}}
                ]}""");

        assertThat(result.ok()).isTrue();
        assertThat(result.batchId()).contains("b-1");
        List<RawMessage> messages = result.messages();
        assertThat(messages).extracting(RawMessage::deviceKey)
                .containsExactly("meter-001", "meter-002", "meter-001");
        assertThat(messages).allSatisfy(m -> {
            assertThat(m.productKey()).isNull();
            assertThat(m.type()).isEqualTo(MessageType.PROPERTY);
            assertThat(m.receivedAt()).isEqualTo(NOW);
            assertThat(m.attributes()).containsEntry("gateway", "gw-0001")
                    .containsEntry("gatewayProductKey", "gwpk")
                    .containsEntry("topic", "conduit/gwpk/gw-0001/up/sub/property");
            assertThat(text(m)).doesNotContain("deviceKey");
        });
        assertThat(text(messages.get(0))).isEqualTo("{\"ts\":1760400000000,\"params\":{\"Ua\":220.10,\"Ia\":0}}");
        assertThat(text(messages.get(2))).isEqualTo("{\"ts\":1760400001000,\"params\":{\"Ua\":221}}");
    }

    @Test
    void flatJsonEntryKept() {
        var result = split(MessageType.PROPERTY, """
                {"devices":[{"deviceKey":"meter-001","ts":1,"Ua":220.5,"on":true,"mode":"A","n":null}]}""");

        assertThat(result.ok()).isTrue();
        assertThat(result.batchId()).isEmpty();
        assertThat(result.messages()).singleElement()
                .satisfies(m -> assertThat(text(m)).isEqualTo("{\"ts\":1,\"Ua\":220.5,\"on\":true,\"mode\":\"A\",\"n\":null}"));
    }

    @Test
    void loginSplitsPerDevice() {
        var result = split(MessageType.PRESENCE_CONNECTED, "{\"devices\":[\"meter-001\",\"meter-002\"]}");

        assertThat(result.ok()).isTrue();
        assertThat(result.messages()).extracting(RawMessage::deviceKey).containsExactly("meter-001", "meter-002");
        assertThat(result.messages()).allSatisfy(m -> {
            assertThat(m.type()).isEqualTo(MessageType.PRESENCE_CONNECTED);
            assertThat(m.payload()).isEmpty();
            assertThat(m.attributes()).containsEntry("gateway", "gw-0001")
                    .containsEntry("topic", "conduit/gwpk/gw-0001/up/sub/login");
        });
    }

    @Test
    void logoutSplitsPerDevice() {
        var result = split(MessageType.PRESENCE_DISCONNECTED, "{\"devices\":[\"meter-003\"]}");

        assertThat(result.messages()).singleElement().satisfies(m -> {
            assertThat(m.type()).isEqualTo(MessageType.PRESENCE_DISCONNECTED);
            assertThat(m.attributes()).containsEntry("topic", "conduit/gwpk/gw-0001/up/sub/logout");
        });
    }

    @Test
    void replyAndShadowEntriesSplitWithoutDeviceKey() {
        var reply = split(MessageType.COMMAND_REPLY,
                "{\"devices\":[{\"deviceKey\":\"meter-001\",\"id\":\"c-1\",\"code\":0}]}");
        var shadow = split(MessageType.SHADOW,
                "{\"devices\":[{\"deviceKey\":\"meter-001\",\"method\":\"get\"}]}");

        assertThat(reply.messages()).singleElement().satisfies(m -> {
            assertThat(m.type()).isEqualTo(MessageType.COMMAND_REPLY);
            assertThat(text(m)).isEqualTo("{\"id\":\"c-1\",\"code\":0}");
        });
        assertThat(shadow.messages()).singleElement().satisfies(m -> {
            assertThat(m.type()).isEqualTo(MessageType.SHADOW);
            assertThat(text(m)).isEqualTo("{\"method\":\"get\"}");
        });
        // 只有属性批次的 id 启用回执（与直连一致：up/reply 不回执）
        assertThat(split(MessageType.COMMAND_REPLY,
                "{\"id\":\"b-1\",\"devices\":[{\"deviceKey\":\"meter-001\",\"id\":\"c-1\",\"code\":0}]}").batchId())
                .isEmpty();
    }

    @Test
    void replyRequiresDeviceKey() {
        assertThat(split(MessageType.COMMAND_REPLY, "{\"devices\":[{\"id\":\"c-1\",\"code\":0}]}").reason())
                .isEqualTo("MISSING_DEVICE_KEY");
    }

    @Test
    void rejects201Entries() {
        StringBuilder sb = new StringBuilder("{\"devices\":[");
        for (int i = 0; i < 201; i++) {
            sb.append(i == 0 ? "" : ",").append("\"meter-").append(1000 + i).append('"');
        }
        sb.append("]}");

        assertThat(split(MessageType.PRESENCE_CONNECTED, sb.toString()).reason()).isEqualTo("TOO_MANY_ENTRIES");
    }

    @Test
    void accepts200Entries() {
        StringBuilder sb = new StringBuilder("{\"devices\":[");
        for (int i = 0; i < 200; i++) {
            sb.append(i == 0 ? "" : ",").append("{\"deviceKey\":\"meter-").append(1000 + i).append("\",\"ts\":1}");
        }
        sb.append("]}");

        assertThat(split(MessageType.PROPERTY, sb.toString()).messages()).hasSize(200);
    }

    @Test
    void rejectsOver256KiB() {
        String padding = "x".repeat(256 * 1024);
        String json = "{\"devices\":[{\"deviceKey\":\"meter-001\",\"ts\":1,\"note\":\"" + padding + "\"}]}";

        assertThat(split(MessageType.PROPERTY, json).reason()).isEqualTo("PAYLOAD_TOO_LARGE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"devices\":null}", "{\"devices\":{}}", "{\"devices\":\"meter-001\"}"})
    void rejectsMissingDevices(String json) {
        assertThat(split(MessageType.PROPERTY, json).reason()).isEqualTo("MISSING_DEVICES");
    }

    @Test
    void rejectsEmptyDevices() {
        assertThat(split(MessageType.PRESENCE_CONNECTED, "{\"devices\":[]}").reason()).isEqualTo("EMPTY_DEVICES");
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "conduit-transport", "bad key", "-meter"})
    void rejectsInvalidDeviceKey(String key) {
        assertThat(split(MessageType.PROPERTY, "{\"devices\":[{\"deviceKey\":\"" + key + "\",\"ts\":1}]}").reason())
                .isEqualTo("INVALID_DEVICE_KEY");
        assertThat(split(MessageType.PRESENCE_CONNECTED, "{\"devices\":[\"" + key + "\"]}").reason())
                .isEqualTo("INVALID_DEVICE_KEY");
    }

    @Test
    void rejectsNonStringDeviceKeys() {
        assertThat(split(MessageType.PROPERTY, "{\"devices\":[{\"deviceKey\":123,\"ts\":1}]}").reason())
                .isEqualTo("INVALID_DEVICE_KEY");
        assertThat(split(MessageType.PRESENCE_CONNECTED, "{\"devices\":[123]}").reason())
                .isEqualTo("INVALID_DEVICE_KEY");
    }

    @Test
    void rejectsNonObjectEntries() {
        assertThat(split(MessageType.PROPERTY, "{\"devices\":[\"meter-001\"]}").reason()).isEqualTo("INVALID_ENTRY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "[1,2]", "\"str\"", "{\"devices\":[\"meter-001\"]} trailing", ""})
    void rejectsNonJsonOrNonObject(String json) {
        assertThat(split(MessageType.PRESENCE_CONNECTED, json).reason()).isEqualTo("INVALID_JSON");
    }

    @Test
    void invalidBatchIdOnlyDisablesAck() {
        var nonString = split(MessageType.PROPERTY, "{\"id\":7,\"devices\":[{\"deviceKey\":\"meter-001\",\"ts\":1}]}");
        var tooLong = split(MessageType.PROPERTY,
                "{\"id\":\"" + "i".repeat(129) + "\",\"devices\":[{\"deviceKey\":\"meter-001\",\"ts\":1}]}");

        assertThat(nonString.ok()).isTrue();
        assertThat(nonString.batchId()).isEqualTo(Optional.empty());
        assertThat(tooLong.ok()).isTrue();
        assertThat(tooLong.batchId()).isEmpty();
    }
}
