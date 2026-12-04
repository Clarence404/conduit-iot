package dev.conduit.server.ota;

import dev.conduit.server.ota.OtaMessage.Inform;
import dev.conduit.server.ota.OtaMessage.Progress;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link OtaMessageParser} 的单元测试（V0.4-C spec 4.2）：两种合法报文；method 缺失 / 未知；step 未知；percent 越界或小数；
 * FAILED 时 code 缺失或为 0；message 超长；含 NUL；version 不合规则；id 超长。
 */
class OtaMessageParserTest {

    private static OtaMessage parse(String json) {
        return OtaMessageParser.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertInvalid(String json) {
        assertThatThrownBy(() -> parse(json))
                .isInstanceOfSatisfying(DecodeException.class,
                        e -> assertThat(e.reason()).isEqualTo(DeadReason.INVALID_OTA));
    }

    @Test
    void parsesInform() {
        assertThat(parse("{\"method\":\"inform\",\"version\":\"1.2.0\"}")).isEqualTo(new Inform("1.2.0"));
        assertThat(parse("{\"method\":\"inform\",\"version\":\"V2_0+build.7-rc\",\"extra\":1}"))
                .isEqualTo(new Inform("V2_0+build.7-rc"));
        assertThat(parse("{\"method\":\"inform\",\"version\":\"" + "9".repeat(32) + "\"}"))
                .isEqualTo(new Inform("9".repeat(32)));
    }

    @Test
    void parsesProgress() {
        assertThat(parse("{\"method\":\"progress\",\"id\":\"u-01J\",\"step\":\"DOWNLOADING\",\"percent\":30}"))
                .isEqualTo(new Progress("u-01J", "DOWNLOADING", 30, null, null));
        assertThat(parse("{\"method\":\"progress\",\"id\":\"u-01J\",\"step\":\"VERIFYING\"}"))
                .isEqualTo(new Progress("u-01J", "VERIFYING", null, null, null));
        assertThat(parse("{\"method\":\"progress\",\"id\":\"u-01J\",\"step\":\"INSTALLING\",\"percent\":100,"
                + "\"code\":0,\"message\":null}"))
                .isEqualTo(new Progress("u-01J", "INSTALLING", 100, 0, null));
        assertThat(parse("{\"method\":\"progress\",\"id\":\"u-01J\",\"step\":\"FAILED\",\"percent\":0,"
                + "\"code\":-3,\"message\":\"校验失败\"}"))
                .isEqualTo(new Progress("u-01J", "FAILED", 0, -3, "校验失败"));
        Progress longest = (Progress) parse("{\"method\":\"progress\",\"id\":\"" + "x".repeat(64)
                + "\",\"step\":\"FAILED\",\"code\":1,\"message\":\"" + "长".repeat(256) + "\"}");
        assertThat(longest.message()).hasSize(256);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"version\":\"1.0.0\"}",
            "{\"method\":\"report\",\"version\":\"1.0.0\"}",
            "{\"method\":\"INFORM\",\"version\":\"1.0.0\"}",
            "{\"method\":1,\"version\":\"1.0.0\"}",
            "{\"method\":null}",
            "not json",
            "[1]",
            "{\"method\":\"inform\",\"version\":\"1.0\"} trailing"
    })
    void missingOrUnknownMethodIsRejected(String json) {
        assertInvalid(json);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"method\":\"inform\"}",
            "{\"method\":\"inform\",\"version\":\"\"}",
            "{\"method\":\"inform\",\"version\":\".1.0\"}",
            "{\"method\":\"inform\",\"version\":\"1.0 beta\"}",
            "{\"method\":\"inform\",\"version\":1}",
            "{\"method\":\"inform\",\"version\":\"1.0.0\\u0000\"}"
    })
    void invalidVersionIsRejected(String json) {
        assertInvalid(json);
    }

    @Test
    void tooLongVersionIsRejected() {
        assertInvalid("{\"method\":\"inform\",\"version\":\"" + "9".repeat(33) + "\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"method\":\"progress\",\"id\":\"u-1\"}",
            "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"REBOOTING\"}",
            "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"downloading\"}",
            "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":3}"
    })
    void missingOrUnknownStepIsRejected(String json) {
        assertInvalid(json);
    }

    @ParameterizedTest
    @ValueSource(strings = {"101", "-1", "50.5", "\"50\"", "true"})
    void invalidPercentIsRejected(String percent) {
        assertInvalid("{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"DOWNLOADING\",\"percent\":" + percent + "}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"FAILED\"}",
            "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"FAILED\",\"code\":0}",
            "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"FAILED\",\"code\":null}",
            "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"FAILED\",\"code\":1.5}",
            "{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"DOWNLOADING\",\"code\":\"0\"}"
    })
    void failedWithoutNonZeroCodeOrNonIntegerCodeIsRejected(String json) {
        assertInvalid(json);
    }

    @Test
    void tooLongMessageIsRejected() {
        assertInvalid("{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"FAILED\",\"code\":1,\"message\":\""
                + "x".repeat(257) + "\"}");
        assertInvalid("{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"FAILED\",\"code\":1,\"message\":5}");
    }

    @Test
    void nulIsRejected() {
        assertInvalid("{\"method\":\"progress\",\"id\":\"u-\\u00001\",\"step\":\"DOWNLOADING\"}");
        assertInvalid("{\"method\":\"progress\",\"id\":\"u-1\",\"step\":\"FAILED\",\"code\":1,\"message\":\"a\\u0000b\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"method\":\"progress\",\"step\":\"DOWNLOADING\"}",
            "{\"method\":\"progress\",\"id\":\"\",\"step\":\"DOWNLOADING\"}",
            "{\"method\":\"progress\",\"id\":7,\"step\":\"DOWNLOADING\"}"
    })
    void missingOrInvalidIdIsRejected(String json) {
        assertInvalid(json);
    }

    @Test
    void tooLongIdIsRejected() {
        assertInvalid("{\"method\":\"progress\",\"id\":\"" + "x".repeat(65) + "\",\"step\":\"DOWNLOADING\"}");
    }
}
