package dev.conduit.server.shadow;

import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 设备影子上行报文（up/shadow）的解析：ack / get 正例，以及各类不合法报文进 INVALID_SHADOW。 */
class ShadowMessageParserTest {

    private static ShadowMessage parse(String json) {
        return ShadowMessageParser.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertInvalid(String json) {
        assertThatThrownBy(() -> parse(json))
                .isInstanceOf(DecodeException.class)
                .extracting(e -> ((DecodeException) e).reason())
                .isEqualTo(DeadReason.INVALID_SHADOW);
    }

    @Test
    void ackSuccess() {
        ShadowMessage m = parse("{\"method\":\"ack\",\"version\":7,\"code\":0,\"message\":\"ok\"}");
        assertThat(m.method()).isEqualTo(ShadowMessage.Method.ACK);
        assertThat(m.version()).isEqualTo(7);
        assertThat(m.code()).isZero();
        assertThat(m.message()).isEqualTo("ok");
        assertThat(m.property()).isNull();
        assertThat(m.accepted()).isTrue();
    }

    @Test
    void ackRejectWithProperty() {
        ShadowMessage m = parse("{\"method\":\"ack\",\"version\":3,\"code\":12,\"message\":\"超出设备能力\","
                + "\"property\":\"powerLimit\"}");
        assertThat(m.accepted()).isFalse();
        assertThat(m.code()).isEqualTo(12);
        assertThat(m.message()).isEqualTo("超出设备能力");
        assertThat(m.property()).isEqualTo("powerLimit");
    }

    @Test
    void ackVersionZeroAndNullOptionalsAreAccepted() {
        ShadowMessage m = parse("{\"method\":\"ack\",\"version\":0,\"code\":0,\"message\":null,\"property\":null}");
        assertThat(m.version()).isZero();
        assertThat(m.message()).isNull();
        assertThat(m.property()).isNull();
    }

    @Test
    void messageOf256CodePointsIsAccepted() {
        String text = "阀".repeat(256);
        assertThat(parse("{\"method\":\"ack\",\"version\":1,\"code\":1,\"message\":\"" + text + "\"}").message())
                .isEqualTo(text);
    }

    @Test
    void get() {
        ShadowMessage m = parse("{\"method\":\"get\"}");
        assertThat(m.method()).isEqualTo(ShadowMessage.Method.GET);
    }

    @Test
    void getIgnoresOtherFields() {
        assertThat(parse("{\"method\":\"get\",\"version\":\"x\"}").method()).isEqualTo(ShadowMessage.Method.GET);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "not json",
            "[1,2]",
            "\"ack\"",
            "{}",
            "{\"method\":\"set\"}",
            "{\"method\":\"ACK\",\"version\":1,\"code\":0}",
            "{\"method\":1}",
            "{\"method\":\"ack\",\"code\":0}",
            "{\"method\":\"ack\",\"version\":-1,\"code\":0}",
            "{\"method\":\"ack\",\"version\":1.5,\"code\":0}",
            "{\"method\":\"ack\",\"version\":\"7\",\"code\":0}",
            "{\"method\":\"ack\",\"version\":99999999999999999999999,\"code\":0}",
            "{\"method\":\"ack\",\"version\":1}",
            "{\"method\":\"ack\",\"version\":1,\"code\":\"0\"}",
            "{\"method\":\"ack\",\"version\":1,\"code\":3000000000}",
            "{\"method\":\"ack\",\"version\":1,\"code\":1,\"message\":5}",
            "{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":5}",
            "{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"\"}",
            "{\"method\":\"ack\",\"version\":1,\"code\":1,\"message\":\"a\u0000b\"}",
            "{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"a\u0000\"}",
            "{\"method\":\"get\"} trailing"
    })
    void invalidPayloadsAreDeadLettered(String json) {
        assertInvalid(json);
    }

    @Test
    void messageLongerThan256IsInvalid() {
        assertInvalid("{\"method\":\"ack\",\"version\":1,\"code\":1,\"message\":\"" + "x".repeat(257) + "\"}");
    }

    @Test
    void propertyLongerThan64IsInvalid() {
        assertInvalid("{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"" + "p".repeat(65) + "\"}");
    }

    @Test
    void propertyMustBeAnIdentifier() {
        // 与物模型标识同一规则 ^[A-Za-z][A-Za-z0-9_]{0,63}$：换行、回车、空格、数字开头、其他符号都不合法
        assertInvalid("{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"power\\nLimit\"}");
        assertInvalid("{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"powerLimit\\r\"}");
        assertInvalid("{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"power Limit\"}");
        assertInvalid("{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"1power\"}");
        assertInvalid("{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"功率\"}");
        assertInvalid("{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"p-1\"}");
        assertThat(parse("{\"method\":\"ack\",\"version\":1,\"code\":1,\"property\":\"p" + "_".repeat(63) + "\"}")
                .property()).hasSize(64);
    }
}
