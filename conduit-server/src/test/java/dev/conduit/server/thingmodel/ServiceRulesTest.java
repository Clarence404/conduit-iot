package dev.conduit.server.thingmodel;

import dev.conduit.server.thingmodel.ThingModelDtos.EnumItemRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceParamRequest;
import dev.conduit.server.thingmodel.ThingModelDtos.ServiceRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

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
        assertThat(ServiceRules.check(ok(null))).isEmpty();
        assertThat(ServiceRules.check(ok(List.of()))).isEmpty();
    }

    @Test
    void rejectsBadIdentifierNameDescription() {
        assertThat(ServiceRules.check(svc("1bad", "x", null, null, 10))).anyMatch(e -> e.contains("标识"));
        assertThat(ServiceRules.check(svc(null, "x", null, null, 10))).anyMatch(e -> e.contains("标识"));
        assertThat(ServiceRules.check(svc("a", "n".repeat(65), null, null, 10))).anyMatch(e -> e.contains("名称"));
        assertThat(ServiceRules.check(svc("a", " ", null, null, 10))).anyMatch(e -> e.contains("名称"));
        assertThat(ServiceRules.check(svc("a", "x", "d".repeat(257), null, 10))).anyMatch(e -> e.contains("说明"));
    }

    @Test
    void rejectsMoreThan16Params() {
        List<ServiceParamRequest> params = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            params.add(param("p" + i, "INT"));
        }
        assertThat(ServiceRules.check(ok(params))).anyMatch(e -> e.contains("16"));
        assertThat(ServiceRules.check(ok(params.subList(0, 16)))).isEmpty();
    }

    @Test
    void rejectsDuplicateParamIdentifier() {
        assertThat(ServiceRules.check(ok(List.of(param("a", "INT"), param("a", "BOOL")))))
                .anyMatch(e -> e.contains("重复"));
    }

    @Test
    void rejectsParamConstraintViolations() {
        assertThat(ServiceRules.check(ok(List.of(param("e", "ENUM"))))).anyMatch(e -> e.contains("枚举"));
        assertThat(ServiceRules.check(ok(List.of(
                new ServiceParamRequest("n", "n", "INT", true, null, null, 2, null, null)))))
                .anyMatch(e -> e.contains("小数"));
        assertThat(ServiceRules.check(ok(List.of(
                new ServiceParamRequest("n", "n", "DOUBLE", true, 5.0, 1.0, null, null, null)))))
                .anyMatch(e -> e.contains("最小值"));
        assertThat(ServiceRules.check(ok(List.of(param("n", "NOPE"))))).anyMatch(e -> e.contains("数据类型"));
        assertThat(ServiceRules.check(ok(List.of(param("1x", "INT"))))).anyMatch(e -> e.contains("标识"));
    }

    @Test
    void timeoutBounds() {
        assertThat(ServiceRules.check(svc("a", "x", null, null, 4))).anyMatch(e -> e.contains("超时"));
        assertThat(ServiceRules.check(svc("a", "x", null, null, 61))).anyMatch(e -> e.contains("超时"));
        assertThat(ServiceRules.check(svc("a", "x", null, null, 5))).isEmpty();
        assertThat(ServiceRules.check(svc("a", "x", null, null, 60))).isEmpty();
    }

    @Test
    void timeoutDefaultsTo10() {
        assertThat(ServiceRules.check(svc("a", "x", null, null, null))).isEmpty();
        assertThat(ServiceRules.effectiveTimeout(null)).isEqualTo(10);
        assertThat(ServiceRules.effectiveTimeout(25)).isEqualTo(25);
    }
}
