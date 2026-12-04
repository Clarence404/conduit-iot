package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link CredentialResponder} 的设备侧规则：确认、去重、过期、先试新密钥再回退、60 秒重试、拒绝演示、连上新密钥才删旧密钥。 */
class CredentialResponderTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEVICE = "dk-001";
    private static final String SALT = "00112233445566778899aabbccddeeff";
    private static final long NOW = 1_764_000_000_000L;
    private static final long EXPIRES = NOW + 3_600_000L;

    private final CredentialResponder responder =
            new CredentialResponder(DEVICE, "old-secret", false, new Random(1));

    private static byte[] message(String currentSecret, String id, String newSecret, long expiresAt) throws Exception {
        return CredentialDecryptorTest.encrypt(currentSecret, SALT, DEVICE, id, newSecret, expiresAt)
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode json(Optional<byte[]> bytes) throws Exception {
        assertThat(bytes).isPresent();
        return JSON.readTree(bytes.get());
    }

    @Test
    void acksAndSwitchesToNewSecret() throws Exception {
        JsonNode ack = json(responder.handle(message("old-secret", "r-1", "new-secret", EXPIRES), NOW));

        assertThat(ack.get("id").asText()).isEqualTo("r-1");
        assertThat(ack.get("code").asInt()).isZero();
        assertThat(responder.nextPassword(NOW)).isEqualTo("new-secret");
        assertThat(responder.shouldSwitch("old-secret", NOW)).isTrue();
    }

    @Test
    void duplicateIdResendsSameAck() throws Exception {
        byte[] first = responder.handle(message("old-secret", "r-1", "new-secret", EXPIRES), NOW).orElseThrow();
        // 同一 id 的重发（密文可以是任何内容）：只重发上次确认，不再改状态
        byte[] again = responder.handle(message("old-secret", "r-1", "other-secret", EXPIRES), NOW + 1000)
                .orElseThrow();

        assertThat(again).isEqualTo(first);
        assertThat(responder.nextPassword(NOW)).isEqualTo("new-secret");
    }

    @Test
    void expiredMessageIgnored() throws Exception {
        assertThat(responder.handle(message("old-secret", "r-1", "new-secret", NOW - 1), NOW)).isEmpty();
        assertThat(responder.nextPassword(NOW)).isEqualTo("old-secret");
        assertThat(responder.handle("not json".getBytes(StandardCharsets.UTF_8), NOW)).isEmpty();
    }

    @Test
    void undecryptableMessageIsAnsweredWithCode1() throws Exception {
        JsonNode ack = json(responder.handle(message("someone-elses-secret", "r-1", "new-secret", EXPIRES), NOW));

        assertThat(ack.get("code").asInt()).isEqualTo(1);
        assertThat(responder.nextPassword(NOW)).isEqualTo("old-secret");
    }

    @Test
    void pendingTriedFirstThenCurrent() throws Exception {
        responder.handle(message("old-secret", "r-1", "new-secret", EXPIRES), NOW);

        assertThat(responder.nextPassword(NOW)).isEqualTo("new-secret");
        responder.rejected("new-secret", NOW);
        assertThat(responder.nextPassword(NOW + 1000)).isEqualTo("old-secret");

        // 又来一条轮换：平台用它认定的当前密钥（旧密钥）加密，未生效的新密钥解不开，回退到当前密钥解开
        JsonNode ack = json(responder.handle(message("old-secret", "r-2", "newer-secret", EXPIRES), NOW + 2000));
        assertThat(ack.get("code").asInt()).isZero();
        assertThat(responder.nextPassword(NOW + 2000)).isEqualTo("newer-secret");
    }

    @Test
    void fallbackRetriesNewSecretEvery60s() throws Exception {
        responder.handle(message("old-secret", "r-1", "new-secret", EXPIRES), NOW);
        responder.rejected("new-secret", NOW);

        assertThat(responder.nextPassword(NOW + 59_999)).isEqualTo("old-secret");
        assertThat(responder.shouldSwitch("old-secret", NOW + 59_999)).isFalse();
        assertThat(responder.nextPassword(NOW + 60_000)).isEqualTo("new-secret");
        assertThat(responder.shouldSwitch("old-secret", NOW + 60_000)).isTrue();
        responder.rejected("new-secret", NOW + 60_000);
        assertThat(responder.nextPassword(NOW + 119_999)).isEqualTo("old-secret");
        assertThat(responder.nextPassword(NOW + 120_000)).isEqualTo("new-secret");
        // 到 expiresAt 之后丢弃新密钥
        assertThat(responder.nextPassword(EXPIRES + 1)).isEqualTo("old-secret");
        assertThat(responder.shouldSwitch("old-secret", EXPIRES + 1)).isFalse();
        assertThat(responder.nextPassword(EXPIRES + 120_000)).isEqualTo("old-secret");
    }

    @Test
    void rejectingDeviceAnswersCode1() throws Exception {
        CredentialResponder rejecting = new CredentialResponder(DEVICE, "old-secret", true, new Random(1));

        JsonNode ack = json(rejecting.handle(message("old-secret", "r-1", "new-secret", EXPIRES), NOW));

        assertThat(ack.get("id").asText()).isEqualTo("r-1");
        assertThat(ack.get("code").asInt()).isEqualTo(1);
        assertThat(ack.get("message").asText()).isEqualTo("设备不支持在线轮换");
        assertThat(rejecting.nextPassword(NOW)).isEqualTo("old-secret");
    }

    @Test
    void deletesOldOnlyAfterConnectingWithNew() throws Exception {
        responder.handle(message("old-secret", "r-1", "new-secret", EXPIRES), NOW);

        // 用旧密钥连上（新密钥被拒后的回退）不删除任何密钥
        responder.connected("old-secret");
        assertThat(responder.shouldSwitch("old-secret", NOW)).isTrue();
        // 用新密钥连上才让它成为当前密钥
        responder.connected("new-secret");
        assertThat(responder.nextPassword(NOW + 1_000_000)).isEqualTo("new-secret");
        assertThat(responder.shouldSwitch("new-secret", NOW)).isFalse();
        // 此后即使新密钥再被报告被拒也无影响（已是当前密钥）
        responder.rejected("new-secret", NOW);
        assertThat(responder.nextPassword(NOW + 1)).isEqualTo("new-secret");
    }
}
