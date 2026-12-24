package dev.conduit.server.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.conduit.server.thingmodel.EnumItem;
import dev.conduit.server.thingmodel.ServiceParam;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.LocalizedMessage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指令参数校验：按服务定义的输入参数检查下发请求中的参数值，并规范化为后续可直接存储、下发的类型。
 * DOUBLE 只接受有限数字（不接受超出 double 范围的数字，舍入后溢出也拒绝）。无状态工具类。
 * <p>国际化 A：错误说明是目录键 + 原始参数（{@link LocalizedMessage}），按请求语言生成文字；指令参数用
 * {@code message.paramValue.*}（「参数 x：…」），期望值用 {@code message.desiredValue.*}（「属性 x：…」）。
 */
public final class CommandParamValidator {

    /** 错误说明的主语：决定目录键前缀。 */
    public enum Subject {
        /** 指令参数：「参数 {0}：…」。 */
        PARAM("message.paramValue."),
        /** 期望值属性：「属性 {0}：…」。 */
        PROPERTY("message.desiredValue.");

        private final String prefix;

        Subject(String prefix) {
            this.prefix = prefix;
        }

        LocalizedMessage message(String reason, String identifier, Object... more) {
            Object[] args = new Object[more.length + 1];
            args[0] = identifier;
            System.arraycopy(more, 0, args, 1, more.length);
            return LocalizedMessage.of(prefix + reason, args);
        }
    }

    /** TEXT 参数值的字符数上限，与回执 message 一致。 */
    static final int MAX_TEXT_LENGTH = 256;

    private CommandParamValidator() {
    }

    /**
     * 校验并规范化参数。
     * <p>规则：params 为 null 或 JSON null 视为 {}；不是对象则报错；值为 JSON null 视同未提供；
     * INT 只接受 JSON 整数（1.0 也拒绝）；DOUBLE 只接受有限数字（超出 double 范围、舍入后溢出都拒绝）并按 decimals 四舍五入（HALF_UP），
     * 上下限在舍入后判断；ENUM 接受匹配枚举项的整数；TEXT 不超过 256 字符。
     *
     * @param defs   服务的输入参数定义
     * @param params 请求中的参数
     * @return 按定义顺序、只含已提供参数的规范化映射（INT/ENUM 为 Long，DOUBLE 为 Double，BOOL 为 Boolean，TEXT 为 String）
     * @throws ApiException 400 INVALID_PARAMS：不是 JSON 对象（变体 notObject），或列出全部不合格参数
     *                      （{@link ApiException#badRequestJoined}，中文形如「参数 open：必须是布尔值；参数 x：未定义的参数」）
     */
    public static Map<String, Object> validate(List<ServiceParam> defs, JsonNode params) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (params == null || params.isNull()) {
            params = JsonNodeFactory.instance.objectNode();
        }
        if (!params.isObject()) {
            throw ApiException.badRequest("INVALID_PARAMS", "notObject");
        }
        List<LocalizedMessage> errors = new ArrayList<>();
        List<String> known = new ArrayList<>();
        for (ServiceParam def : defs) {
            known.add(def.identifier());
            JsonNode v = params.get(def.identifier());
            if (v == null || v.isNull()) {
                if (def.required()) {
                    errors.add(Subject.PARAM.message("required", def.identifier()));
                }
                continue;
            }
            Object value = convertValue(def, v, Subject.PARAM, errors);
            if (value != null) {
                result.put(def.identifier(), value);
            }
        }
        params.fieldNames().forEachRemaining(name -> {
            if (!known.contains(name)) {
                errors.add(Subject.PARAM.message("undefined", name));
            }
        });
        if (!errors.isEmpty()) {
            throw ApiException.badRequestJoined("INVALID_PARAMS", errors);
        }
        return result;
    }

    /**
     * 按一个参数（或属性）定义校验并规范化单个非 null 值，规则同 {@link #validate}；设备影子的期望值校验也复用本方法，
     * 保证两处的类型与约束规则一致。
     *
     * @param def     类型与约束（min / max / decimals / enumItems）
     * @param v       非 null、非 JSON null 的值
     * @param subject 错误说明的主语（参数或属性），标识取 {@code def.identifier()}
     * @param errors  不合格时追加形如「参数 open：必须是布尔值」的说明
     * @return 规范化后的值（INT/ENUM 为 Long，DOUBLE 为 Double，BOOL 为 Boolean，TEXT 为 String）；不合格返回 null
     */
    public static Object convertValue(ServiceParam def, JsonNode v, Subject subject, List<LocalizedMessage> errors) {
        String id = def.identifier();
        if (v.isContainerNode()) {
            errors.add(subject.message("container", id));
            return null;
        }
        switch (def.dataType()) {
            case BOOL:
                if (!v.isBoolean()) {
                    errors.add(subject.message("bool", id));
                    return null;
                }
                return v.booleanValue();
            case INT: {
                if (!v.isIntegralNumber() || !v.canConvertToLong()) {
                    errors.add(subject.message("int", id));
                    return null;
                }
                long n = v.longValue();
                return inRange(def, subject, BigDecimal.valueOf(n), errors) ? (Object) n : null;
            }
            case DOUBLE: {
                // 1e400 会解析为 Infinity 的 DoubleNode（decimalValue() 抛异常），400 位整数是 BigIntegerNode
                // （doubleValue() 为 Infinity）；任何数值节点都要先确认能表示为有限 double
                if (!v.isNumber() || !Double.isFinite(v.doubleValue())) {
                    errors.add(subject.message("number", id));
                    return null;
                }
                BigDecimal d = v.decimalValue();
                if (def.decimals() != null) {
                    d = d.setScale(def.decimals(), RoundingMode.HALF_UP);
                }
                double out = d.doubleValue();
                if (!Double.isFinite(out)) {
                    errors.add(subject.message("number", id));
                    return null;
                }
                return inRange(def, subject, d, errors) ? (Object) out : null;
            }
            case ENUM: {
                if (!v.isIntegralNumber() || !v.canConvertToLong() || !isEnumValue(def, v.longValue())) {
                    errors.add(subject.message("enum", id));
                    return null;
                }
                return v.longValue();
            }
            case TEXT:
                if (!v.isTextual()) {
                    errors.add(subject.message("text", id));
                    return null;
                }
                if (v.textValue().length() > MAX_TEXT_LENGTH) {
                    errors.add(subject.message("textTooLong", id, MAX_TEXT_LENGTH));
                    return null;
                }
                return v.textValue();
            default:
                errors.add(subject.message("unsupportedType", id));
                return null;
        }
    }

    private static boolean isEnumValue(ServiceParam def, long value) {
        if (def.enumItems() == null) {
            return false;
        }
        for (EnumItem item : def.enumItems()) {
            if (item.value() == value) {
                return true;
            }
        }
        return false;
    }

    /** 检查上下限，越界时追加错误。 */
    private static boolean inRange(ServiceParam def, Subject subject, BigDecimal v, List<LocalizedMessage> errors) {
        if (def.min() != null && v.compareTo(BigDecimal.valueOf(def.min())) < 0) {
            errors.add(subject.message("min", def.identifier(), num(def.min())));
            return false;
        }
        if (def.max() != null && v.compareTo(BigDecimal.valueOf(def.max())) > 0) {
            errors.add(subject.message("max", def.identifier(), num(def.max())));
            return false;
        }
        return true;
    }

    /** 边界值不带多余小数点，如 1 而不是 1.0。 */
    private static String num(double d) {
        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }
}
