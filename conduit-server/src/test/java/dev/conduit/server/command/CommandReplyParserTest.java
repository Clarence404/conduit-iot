package dev.conduit.server.command;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.command.CommandReplyParser.Reply;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 设备回执解析（spec 4.2）：合法回执原样取出；任何不合法都抛 INVALID_REPLY。 */
class CommandReplyParserTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Reply parse(String json) {
        return CommandReplyParser.parse(json.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertInvalid(String json) {
        assertThatThrownBy(() -> parse(json))
                .isInstanceOf(DecodeException.class)
                .extracting(e -> ((DecodeException) e).reason())
                .isEqualTo(DeadReason.INVALID_REPLY);
    }

    @Test
    void parsesFullReply() throws Exception {
        Reply r = parse("{\"id\":\"c-01JD3K\",\"code\":0,\"message\":\"ok\",\"data\":{\"valve\":\"closed\",\"n\":[1,2]}}");
        assertThat(r.id()).isEqualTo("c-01JD3K");
        assertThat(r.code()).isZero();
        assertThat(r.message()).isEqualTo("ok");
        assertThat(r.data()).isEqualTo(JSON.readTree("{\"valve\":\"closed\",\"n\":[1,2]}"));
    }

    @Test
    void messageAndDataAreOptional() {
        Reply r = parse("{\"id\":\"c-1\",\"code\":-1}");
        assertThat(r.code()).isEqualTo(-1);
        assertThat(r.message()).isNull();
        assertThat(r.data()).isNull();
    }

    @Test
    void explicitNullsAreTreatedAsAbsent() {
        Reply r = parse("{\"id\":\"c-1\",\"code\":2,\"message\":null,\"data\":null}");
        assertThat(r.message()).isNull();
        assertThat(r.data()).isNull();
    }

    @Test
    void messageOf256CharactersIsAccepted() {
        String msg = "阀".repeat(256);
        assertThat(parse("{\"id\":\"c-1\",\"code\":0,\"message\":\"" + msg + "\"}").message()).isEqualTo(msg);
    }

    @Test
    void dataOfExactly4KiBIsAccepted() {
        // {"s":"xxx…"} 序列化后恰好 4096 字节
        String filler = "x".repeat(4096 - "{\"s\":\"\"}".length());
        assertThat(parse("{\"id\":\"c-1\",\"code\":0,\"data\":{\"s\":\"" + filler + "\"}}").data()).isNotNull();
    }

    @Test
    void missingIdIsInvalid() {
        assertInvalid("{\"code\":0}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "1", "null", "{}"})
    void nonStringOrEmptyIdIsInvalid(String id) {
        assertInvalid("{\"id\":" + id + ",\"code\":0}");
    }

    @Test
    void idLongerThan64IsInvalid() {
        assertInvalid("{\"id\":\"" + "c".repeat(65) + "\",\"code\":0}");
    }

    @Test
    void missingCodeIsInvalid() {
        assertInvalid("{\"id\":\"c-1\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"0\"", "0.5", "1.0", "true", "null", "1e2", "2147483648"})
    void nonIntegerCodeIsInvalid(String code) {
        assertInvalid("{\"id\":\"c-1\",\"code\":" + code + "}");
    }

    @Test
    void messageOf257CharactersIsInvalid() {
        assertInvalid("{\"id\":\"c-1\",\"code\":0,\"message\":\"" + "m".repeat(257) + "\"}");
    }

    @Test
    void nonStringMessageIsInvalid() {
        assertInvalid("{\"id\":\"c-1\",\"code\":0,\"message\":12}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"[1,2]", "\"text\"", "3", "true"})
    void nonObjectDataIsInvalid(String data) {
        assertInvalid("{\"id\":\"c-1\",\"code\":0,\"data\":" + data + "}");
    }

    @Test
    void dataOver4KiBIsInvalid() {
        String filler = "x".repeat(4097 - "{\"s\":\"\"}".length());
        assertInvalid("{\"id\":\"c-1\",\"code\":0,\"data\":{\"s\":\"" + filler + "\"}}");
    }

    @Test
    void dataSizeCountsUtf8Bytes() {
        // 1400 个汉字 × 3 字节 > 4096
        assertInvalid("{\"id\":\"c-1\",\"code\":0,\"data\":{\"s\":\"" + "阀".repeat(1400) + "\"}}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "", "[1]", "\"c-1\"", "{\"id\":\"c-1\",\"code\":0", "{\"id\":\"c-1\",\"code\":0} trailing"})
    void nonJsonOrNonObjectIsInvalid(String payload) {
        assertInvalid(payload);
    }

    /** JSON 文本中的 NUL 转义序列（反斜杠 + u0000，共 6 个字符），解析后得到字符 U+0000。 */
    private static final String NUL = "\\" + "u0000";

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"id\":\"c-%s\",\"code\":0}",
            "{\"id\":\"c-1\",\"code\":0,\"message\":\"a%sb\"}",
            "{\"id\":\"c-1\",\"code\":0,\"data\":{\"s\":\"x%s\"}}",
            "{\"id\":\"c-1\",\"code\":0,\"data\":{\"deep\":{\"list\":[1,\"ok\",\"%s\"]}}}",
            "{\"id\":\"c-1\",\"code\":0,\"data\":{\"k%s\":1}}"})
    void nulCharacterIsInvalid(String template) {
        // PostgreSQL 的 text / jsonb 不能保存 NUL 字符，写库会失败；按不合法回执处理
        String payload = template.formatted(NUL);
        assertThat(payload).doesNotContain("\0");
        assertInvalid(payload);
    }

    @Test
    void dataWithoutNulStringsIsAccepted() {
        assertThat(parse("{\"id\":\"c-1\",\"code\":0,\"data\":{\"deep\":{\"list\":[1,\"ok\",null,true]}}}").data())
                .isNotNull();
    }
}
