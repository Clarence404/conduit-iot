package dev.conduit.server.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.EnumItem;
import dev.conduit.server.thingmodel.ServiceParam;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.TestErrorMessages;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@link CommandParamValidator} 的单元测试。 */
class CommandParamValidatorTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static JsonNode json(String s) throws Exception {
        return M.readTree(s);
    }

    private static ServiceParam p(String id, DataType t, boolean required, Double min, Double max, Integer dec,
                                  List<EnumItem> items) {
        return new ServiceParam(id, id, t, required, min, max, dec, items, null);
    }

    private static String error(List<ServiceParam> defs, String params) {
        return TestErrorMessages.zh(
                assertThrows(ApiException.class, () -> CommandParamValidator.validate(defs, json(params))));
    }

    @Test
    void nullOrEmptyPassesWithoutRequired() throws Exception {
        List<ServiceParam> defs = List.of(p("a", DataType.INT, false, null, null, null, null));
        assertThat(CommandParamValidator.validate(defs, null)).isEmpty();
        assertThat(CommandParamValidator.validate(defs, json("null"))).isEmpty();
        assertThat(CommandParamValidator.validate(defs, json("{}"))).isEmpty();
        assertThat(CommandParamValidator.validate(List.of(), json("{}"))).isEmpty();
    }

    @Test
    void normalizesValidValuesInDefinitionOrder() throws Exception {
        List<ServiceParam> defs = List.of(
                p("open", DataType.BOOL, true, null, null, null, null),
                p("level", DataType.INT, false, 0.0, 10.0, null, null),
                p("temp", DataType.DOUBLE, false, null, null, 1, null),
                p("mode", DataType.ENUM, false, null, null, null,
                        List.of(new EnumItem(1, "a"), new EnumItem(2, "b"))),
                p("note", DataType.TEXT, false, null, null, null, null),
                p("skipped", DataType.TEXT, false, null, null, null, null));
        Map<String, Object> r = CommandParamValidator.validate(defs,
                json("{\"note\":\"hi\",\"mode\":2,\"temp\":1.25,\"level\":3,\"open\":true}"));
        assertThat(r.keySet()).containsExactly("open", "level", "temp", "mode", "note");
        assertThat(r.get("open")).isEqualTo(true);
        assertThat(r.get("level")).isEqualTo(3L);
        assertThat(r.get("temp")).isEqualTo(1.3);
        assertThat(r.get("mode")).isEqualTo(2L);
        assertThat(r.get("note")).isEqualTo("hi");
    }

    @Test
    void missingRequired() {
        assertThat(error(List.of(p("open", DataType.BOOL, true, null, null, null, null)), "{}"))
                .isEqualTo("参数 open：必填");
    }

    @Test
    void undefinedParam() {
        assertThat(error(List.of(), "{\"x\":1}")).isEqualTo("参数 x：未定义的参数");
    }

    @Test
    void typeMismatches() {
        assertThat(error(List.of(p("open", DataType.BOOL, false, null, null, null, null)), "{\"open\":\"true\"}"))
                .isEqualTo("参数 open：必须是布尔值");
        List<ServiceParam> i = List.of(p("n", DataType.INT, false, null, null, null, null));
        assertThat(error(i, "{\"n\":1.5}")).isEqualTo("参数 n：必须是整数");
        assertThat(error(i, "{\"n\":1.0}")).isEqualTo("参数 n：必须是整数");
        assertThat(error(List.of(p("d", DataType.DOUBLE, false, null, null, null, null)), "{\"d\":\"1\"}"))
                .isEqualTo("参数 d：必须是数值");
        assertThat(error(List.of(p("t", DataType.TEXT, false, null, null, null, null)), "{\"t\":5}"))
                .isEqualTo("参数 t：必须是文本");
    }

    @Test
    void hugeNumberIsRejectedNotCrashed() {
        assertThat(error(List.of(p("d", DataType.DOUBLE, false, null, null, null, null)), "{\"d\":1e400}"))
                .isEqualTo("参数 d：必须是数值");
        assertThat(error(List.of(p("n", DataType.INT, false, null, null, null, null)), "{\"n\":1e400}"))
                .isEqualTo("参数 n：必须是整数");
        assertThat(error(List.of(p("m", DataType.ENUM, false, null, null, null, List.of(new EnumItem(1, "a")))),
                "{\"m\":1e400}")).isEqualTo("参数 m：必须是枚举值之一");
    }

    @Test
    void hugeIntegerLiteralForDoubleIsRejected() {
        String big = "9".repeat(400);
        assertThat(error(List.of(p("d", DataType.DOUBLE, false, null, null, null, null)), "{\"d\":" + big + "}"))
                .isEqualTo("参数 d：必须是数值");
        assertThat(error(List.of(p("d", DataType.DOUBLE, false, null, null, 2, null)), "{\"d\":" + big + "}"))
                .isEqualTo("参数 d：必须是数值");
    }

    @Test
    void rangeChecked() {
        List<ServiceParam> defs = List.of(p("n", DataType.INT, false, 1.0, 5.0, null, null));
        assertThat(error(defs, "{\"n\":0}")).isEqualTo("参数 n：不能小于 1");
        assertThat(error(defs, "{\"n\":6}")).isEqualTo("参数 n：不能大于 5");
    }

    @Test
    void enumMustMatch() {
        List<ServiceParam> defs = List.of(
                p("m", DataType.ENUM, false, null, null, null, List.of(new EnumItem(1, "a"))));
        assertThat(error(defs, "{\"m\":3}")).isEqualTo("参数 m：必须是枚举值之一");
        assertThat(error(defs, "{\"m\":\"1\"}")).isEqualTo("参数 m：必须是枚举值之一");
    }

    @Test
    void textLength() throws Exception {
        List<ServiceParam> defs = List.of(p("t", DataType.TEXT, false, null, null, null, null));
        assertThat(CommandParamValidator.validate(defs, json("{\"t\":\"" + "a".repeat(256) + "\"}"))).hasSize(1);
        assertThat(error(defs, "{\"t\":\"" + "a".repeat(257) + "\"}")).isEqualTo("参数 t：不能超过 256 个字符");
    }

    @Test
    void containerValues() {
        List<ServiceParam> defs = List.of(p("t", DataType.TEXT, false, null, null, null, null));
        assertThat(error(defs, "{\"t\":{}}")).isEqualTo("参数 t：不能是对象或数组");
        assertThat(error(defs, "{\"t\":[1]}")).isEqualTo("参数 t：不能是对象或数组");
    }

    @Test
    void paramsNotObject() {
        assertThat(error(List.of(), "[1]")).isEqualTo("参数必须是 JSON 对象");
        assertThat(error(List.of(), "\"x\"")).isEqualTo("参数必须是 JSON 对象");
    }

    @Test
    void allErrorsListed() {
        List<ServiceParam> defs = List.of(
                p("a", DataType.BOOL, true, null, null, null, null),
                p("b", DataType.INT, false, null, null, null, null));
        assertThat(error(defs, "{\"b\":\"x\",\"z\":1}"))
                .isEqualTo("参数 a：必填；参数 b：必须是整数；参数 z：未定义的参数");
    }
}
