package dev.conduit.transport.mqtt;

import dev.conduit.common.message.MessageType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TopicParserTest {

    @Test
    void parsesPropertyTopic() {
        assertThat(TopicParser.parse("conduit/pk1/dk1/up/property"))
                .contains(new ParsedTopic("pk1", "dk1", MessageType.PROPERTY));
    }

    @Test
    void parsesEventTopic() {
        assertThat(TopicParser.parse("conduit/pk1/dk1/up/event"))
                .contains(new ParsedTopic("pk1", "dk1", MessageType.EVENT));
    }

    @Test
    void parsesCommandReplyTopic() {
        assertThat(TopicParser.parse("conduit/pk1/dk1/up/reply"))
                .contains(new ParsedTopic("pk1", "dk1", MessageType.COMMAND_REPLY));
    }

    @Test
    void parsesConnectedSystemTopic() {
        assertThat(TopicParser.parse("$SYS/brokers/emqx@node1/clients/dk1/connected"))
                .contains(new ParsedTopic(null, "dk1", MessageType.PRESENCE_CONNECTED));
    }

    @Test
    void parsesDisconnectedSystemTopic() {
        assertThat(TopicParser.parse("$SYS/brokers/emqx@node1/clients/dk1/disconnected"))
                .contains(new ParsedTopic(null, "dk1", MessageType.PRESENCE_DISCONNECTED));
    }

    @Test
    void upCredentialIsCredentialAck() {
        assertThat(TopicParser.parse("conduit/pk1/dk1/up/credential"))
                .contains(new ParsedTopic("pk1", "dk1", MessageType.CREDENTIAL_ACK));
    }

    @Test
    void upOtaIsOta() {
        assertThat(TopicParser.parse("conduit/pk1/dk1/up/ota"))
                .contains(new ParsedTopic("pk1", "dk1", MessageType.OTA));
    }

    @Test
    void upShadowIsShadowType() {
        assertThat(TopicParser.parse("conduit/pk1/dk1/up/shadow"))
                .contains(new ParsedTopic("pk1", "dk1", MessageType.SHADOW));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "login, PRESENCE_CONNECTED",
            "logout, PRESENCE_DISCONNECTED",
            "property, PROPERTY",
            "reply, COMMAND_REPLY",
            "shadow, SHADOW"
    })
    void gatewaySubTopicsAreGateway(String sub, MessageType type) {
        assertThat(TopicParser.parse("conduit/gwpk/gw1/up/sub/" + sub))
                .contains(new ParsedTopic("gwpk", "gw1", type, true));
    }

    @Test
    void directTopicsAreNotGateway() {
        assertThat(TopicParser.parse("conduit/pk1/dk1/up/property"))
                .hasValueSatisfying(t -> assertThat(t.gateway()).isFalse());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "conduit/gwpk/gw1/up/sub/event",
            "conduit/gwpk/gw1/up/sub/credential",
            "conduit/gwpk/gw1/up/sub/ota",
            "conduit/gwpk/gw1/up/sub/",
            "conduit/gwpk/gw1/up/sub",
            "conduit/gwpk/gw1/up/sub/property/extra",
            "conduit/gwpk/gw1/down/sub/property",
            "conduit//gw1/up/sub/property",
            "conduit/gwpk//up/sub/property"
    })
    void rejectsUnknownGatewayTopics(String topic) {
        assertThat(TopicParser.parse(topic)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "conduit/pk1/dk1/up/unknown",
            "conduit/pk1/dk1/down/command",
            "conduit/pk1/dk1/down/service",
            "conduit/pk1/dk1/down/reply",
            "conduit/pk1/dk1/up",
            "conduit//dk1/up/property",
            "conduit/pk1//up/property",
            "other/pk1/dk1/up/property",
            "conduit/pk1/dk1/up/property/extra",
            "$SYS/brokers/n/clients/dk1/subscribed",
            "$SYS/brokers/n/stats/connections",
            ""
    })
    void rejectsUnroutableTopics(String topic) {
        assertThat(TopicParser.parse(topic)).isEmpty();
    }
}
