package dev.conduit.server.thingmodel;

import dev.conduit.server.thingmodel.ThingModelDtos.EnumItemRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceParamRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceRequest;
import dev.conduit.server.web.TestErrorMessages;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** 服务定义校验规则（ServiceRules）的单元测试。 */
class ServiceRulesTest {

    private static ServiceParamRequest param(String id, String type) {
        return new ServiceParamRequest(id, "参数", type, true, null, null, null, null, null);
    }

    private static ServiceRequest svc(String id, String name, String desc, List<ServiceParamRequest> params,
                                      Integer timeout) {
        return new ServiceRequest(id, name, desc, params, timeout);
    }

    private static ServiceRequest ok(List<ServiceParamRequest> params) {
        return svc("reboot", "重启", null, params, 10);
    }

    /** 校验结果的中文文字。 */
    private static List<String> errors(ServiceRequest r) {
        return ServiceRules.check(r).stream().map(TestErrorMessages::zh).toList();
    }

    @Test
    void validDefinitionHasNoErrors() {
        ServiceRequest r = svc("setPower", "设置功率", "调节输出功率", List.of(
                new ServiceParamRequest("power", "功率", "DOUBLE", true, 0.0, 100.0, 1, null, "kW"),
                new ServiceParamRequest("mode", "模式", "ENUM", false, null, null, null,
                        List.of(new EnumItemRequest(0, "自动"), new EnumItemRequest(1, "手动")), null)), 30);
        assertThat(ServiceRules.check(r)).isEmpty();
    }

    @Test
    void noParamsIsValid() {
        assertThat(errors(ok(null))).isEmpty();
        assertThat(errors(ok(List.of()))).isEmpty();
    }

    @Test
    void rejectsBadIdentifierNameDescription() {
        assertThat(errors(svc("1bad", "x", null, null, 10))).anyMatch(e -> e.contains("标识"));
        assertThat(errors(svc(null, "x", null, null, 10))).anyMatch(e -> e.contains("标识"));
        assertThat(errors(svc("a", "n".repeat(65), null, null, 10))).anyMatch(e -> e.contains("名称"));
        assertThat(errors(svc("a", " ", null, null, 10))).anyMatch(e -> e.contains("名称"));
        assertThat(errors(svc("a", "x", "d".repeat(257), null, 10))).anyMatch(e -> e.contains("说明"));
    }

    @Test
    void rejectsMoreThan16Params() {
        List<ServiceParamRequest> params = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            params.add(param("p" + i, "INT"));
        }
        assertThat(errors(ok(params))).anyMatch(e -> e.contains("16"));
        assertThat(errors(ok(params.subList(0, 16)))).isEmpty();
    }

    @Test
    void rejectsDuplicateParamIdentifier() {
        assertThat(errors(ok(List.of(param("a", "INT"), param("a", "BOOL")))))
                .anyMatch(e -> e.contains("重复"));
    }

    @Test
    void rejectsParamConstraintViolations() {
        assertThat(errors(ok(List.of(param("e", "ENUM"))))).anyMatch(e -> e.contains("枚举"));
        assertThat(errors(ok(List.of(
                new ServiceParamRequest("n", "n", "INT", true, null, null, 2, null, null)))))
                .anyMatch(e -> e.contains("小数"));
        assertThat(errors(ok(List.of(
                new ServiceParamRequest("n", "n", "DOUBLE", true, 5.0, 1.0, null, null, null)))))
                .anyMatch(e -> e.contains("最小值"));
        assertThat(errors(ok(List.of(param("n", "NOPE"))))).anyMatch(e -> e.contains("数据类型"));
        assertThat(errors(ok(List.of(param("1x", "INT"))))).anyMatch(e -> e.contains("标识"));
    }

    @Test
    void timeoutBounds() {
        assertThat(errors(svc("a", "x", null, null, 4))).anyMatch(e -> e.contains("超时"));
        assertThat(errors(svc("a", "x", null, null, 61))).anyMatch(e -> e.contains("超时"));
        assertThat(errors(svc("a", "x", null, null, 5))).isEmpty();
        assertThat(errors(svc("a", "x", null, null, 60))).isEmpty();
    }

    @Test
    void timeoutDefaultsTo10() {
        assertThat(errors(svc("a", "x", null, null, null))).isEmpty();
        assertThat(ServiceRules.effectiveTimeout(null)).isEqualTo(10);
        assertThat(ServiceRules.effectiveTimeout(25)).isEqualTo(25);
    }

    /** 参数说明带参数标识前缀；每个参数版本的键两种语言目录里都有，参数个数与共用版本对齐。 */
    @Test
    void paramErrorsCarryIdentifierAndHaveEnglishText() {
        ServiceRequest r = ok(List.of(new ServiceParamRequest("m", " ", "ENUM", true, 1.0, null, 9, List.of(
                new EnumItemRequest(1.5, " "), new EnumItemRequest(2, "a"), new EnumItemRequest(2, "b")), "x".repeat(17))));
        assertThat(errors(r)).contains("参数 m：名称不能为空", "参数 m：单位最长 16 个字符", "参数 m：小数位数须在 0～6 之间",
                "参数 m：只有数值类型可以设置范围", "参数 m：枚举值必须是整数：1.5", "参数 m：枚举项名称不能为空",
                "参数 m：枚举值重复：2");
        var messages = TestErrorMessages.create();
        ServiceRules.check(r).forEach(m -> assertThat(messages.resolve(m.key(), m.key(), m.args().toArray(),
                Locale.ENGLISH)).startsWith("Parameter m: ").doesNotContain("{"));
    }
}
