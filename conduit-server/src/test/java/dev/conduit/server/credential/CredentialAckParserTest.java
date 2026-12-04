package dev.conduit.server.credential;

import dev.conduit.server.credential.CredentialAckParser.CredentialAck;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link CredentialAckParser} 的单元测试：合法确认、缺 id、code 非整数、message 超长、含 NUL。 */
class CredentialAckParserTest {

    private static CredentialAck parse(String json) {
        return CredentialAckParser.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertInvalid(String json) {
        assertThatThrownBy(() -> parse(json))
                .isInstanceOfSatisfying(DecodeException.class,
                        e -> assertThat(e.reason()).isEqualTo(DeadReason.INVALID_CREDENTIAL_ACK));
    }

    @Test
    void parsesValidAck() {
        assertThat(parse("{\"id\":\"r-01J\",\"code\":0}")).isEqualTo(new CredentialAck("r-01J", 0, null));
        assertThat(parse("{\"id\":\"r-01J\",\"code\":1,\"message\":\"解密失败\",\"extra\":true}"))
                .isEqualTo(new CredentialAck("r-01J", 1, "解密失败"));
        assertThat(parse("{\"id\":\"r-01J\",\"code\":-2,\"message\":null}"))
                .isEqualTo(new CredentialAck("r-01J", -2, null));
        assertThat(parse("{\"id\":\"" + "x".repeat(64) + "\",\"code\":0,\"message\":\"" + "长".repeat(256) + "\"}")
                .message()).hasSize(256);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"code\":0}",
            "{\"id\":\"\",\"code\":0}",
            "{\"id\":5,\"code\":0}",
            "not json",
            "[1]"
    })
    void missingOrInvalidIdIsRejected(String json) {
        assertInvalid(json);
    }

    @Test
    void tooLongIdIsRejected() {
        assertInvalid("{\"id\":\"" + "x".repeat(65) + "\",\"code\":0}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"id\":\"r-1\"}",
            "{\"id\":\"r-1\",\"code\":\"0\"}",
            "{\"id\":\"r-1\",\"code\":1.5}",
            "{\"id\":\"r-1\",\"code\":99999999999}"
    })
    void nonIntegerCodeIsRejected(String json) {
        assertInvalid(json);
    }

    @Test
    void tooLongMessageIsRejected() {
        assertInvalid("{\"id\":\"r-1\",\"code\":1,\"message\":\"" + "x".repeat(257) + "\"}");
        assertInvalid("{\"id\":\"r-1\",\"code\":1,\"message\":5}");
    }

    @Test
    void nulIsRejected() {
        assertInvalid("{\"id\":\"r-\\u0000\",\"code\":0}");
        assertInvalid("{\"id\":\"r-1\",\"code\":1,\"message\":\"a\\u0000b\"}");
    }
}
