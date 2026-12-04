package dev.conduit.common.command;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link DownlinkCodec} 的编解码往返与缺字段校验。 */
class DownlinkCodecTest {

    private static final DownlinkCommand CMD = new DownlinkCommand(
            "c-01ARZ3NDEKTSV4RRFFQ69G5FAV", "pk1", "dev-1", "down/service",
            "{\"id\":\"c-1\",\"service\":\"reboot\"}", 1_700_000_000_000L);

    @Test
    void roundTrip() {
        Map<String, String> fields = DownlinkCodec.toFields(CMD);
        assertThat(fields).containsOnlyKeys("cid", "pk", "dk", "topic", "payload", "expiresAt");
        assertThat(fields.get("cid")).isEqualTo(CMD.commandId());
        assertThat(fields.get("expiresAt")).isEqualTo("1700000000000");
        assertThat(DownlinkCodec.fromFields(fields)).isEqualTo(CMD);
    }

    @Test
    void shadowKindRoundTrips() {
        DownlinkCommand shadow = new DownlinkCommand("s-1", "pk1", "dev-1", "down/shadow", "{}", 5L,
                DownlinkCommand.Kind.SHADOW);
        assertThat(DownlinkCodec.fromFields(DownlinkCodec.toFields(shadow))).isEqualTo(shadow);
        assertThat(DownlinkCodec.fromFields(DownlinkCodec.toFields(shadow)).kind())
                .isEqualTo(DownlinkCommand.Kind.SHADOW);
    }

    @Test
    void credentialKindRoundTrips() {
        DownlinkCommand cred = new DownlinkCommand("r-1", "pk1", "dev-1", "down/credential", "{}", 5L,
                DownlinkCommand.Kind.CREDENTIAL);
        Map<String, String> fields = DownlinkCodec.toFields(cred);
        assertThat(fields.get("kind")).isEqualTo("CREDENTIAL");
        assertThat(DownlinkCodec.fromFields(fields)).isEqualTo(cred);
    }

    @Test
    void otaKindRoundTrips() {
        DownlinkCommand ota = new DownlinkCommand("o-1", "pk1", "dev-1", "down/ota", "{}", 5L,
                DownlinkCommand.Kind.OTA);
        Map<String, String> fields = DownlinkCodec.toFields(ota);
        assertThat(fields.get("kind")).isEqualTo("OTA");
        assertThat(DownlinkCodec.fromFields(fields)).isEqualTo(ota);
    }

    @Test
    void unknownKindStillRejected() {
        Map<String, String> fields = new HashMap<>(DownlinkCodec.toFields(CMD));
        fields.put("kind", "CREDENTIALS");
        assertThatThrownBy(() -> DownlinkCodec.fromFields(fields)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void entryWithoutKindReadsAsCommand() {
        assertThat(DownlinkCodec.fromFields(DownlinkCodec.toFields(CMD)).kind())
                .isEqualTo(DownlinkCommand.Kind.COMMAND);
    }

    @Test
    void unknownKindThrowsIllegalArgument() {
        Map<String, String> fields = new HashMap<>(DownlinkCodec.toFields(CMD));
        fields.put("kind", "NOPE");
        assertThatThrownBy(() -> DownlinkCodec.fromFields(fields)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingAnyFieldThrows() {
        for (String key : DownlinkCodec.toFields(CMD).keySet()) {
            Map<String, String> fields = new HashMap<>(DownlinkCodec.toFields(CMD));
            fields.remove(key);
            assertThatThrownBy(() -> DownlinkCodec.fromFields(fields))
                    .as("缺 " + key).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void badExpiresAtThrowsIllegalArgument() {
        Map<String, String> fields = new HashMap<>(DownlinkCodec.toFields(CMD));
        fields.put("expiresAt", "abc");
        assertThatThrownBy(() -> DownlinkCodec.fromFields(fields)).isInstanceOf(IllegalArgumentException.class);
    }
}
