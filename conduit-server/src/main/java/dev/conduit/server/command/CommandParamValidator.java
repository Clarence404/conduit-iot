package dev.conduit.server.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.conduit.server.thingmodel.EnumItem;
import dev.conduit.server.thingmodel.ServiceParam;
import dev.conduit.server.web.ApiException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指令参数校验：按服务定义的输入参数检查下发请求中的参数值，并规范化为后续可直接存储、下发的类型。
 * DOUBLE 只接受有限数字（不接受超出 double 范围的数字，舍入后溢出也拒绝）。无状态工具类。
 */
public final class CommandParamValidator {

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
     * @throws ApiException 400，消息列出全部不合格参数，形如「参数 open：必须是布尔值；参数 x：未定义的参数」
     */
    public static Map<String, Object> validate(List<ServiceParam> defs, JsonNode params) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (params == null || params.isNull()) {
            params = JsonNodeFactory.instance.objectNode();
        }
        if (!params.isObject()) {
            throw ApiException.legacyBadRequest("参数必须是 JSON 对象");
        }
        List<String> errors = new ArrayList<>();
        List<String> known = new ArrayList<>();
        for (ServiceParam def : defs) {
            known.add(def.identifier());
            JsonNode v = params.get(def.identifier());
            if (v == null || v.isNull()) {
                if (def.required()) {
                    errors.add(msg("参数 " + def.identifier(), "必填"));
                }
                continue;
            }
            Object value = convertValue(def, v, "参数 " + def.identifier(), errors);
            if (value != null) {
                result.put(def.identifier(), value);
            }
        }
        params.fieldNames().forEachRemaining(name -> {
            if (!known.contains(name)) {
                errors.add("参数 " + name + "：未定义的参数");
            }
        });
        if (!errors.isEmpty()) {
            throw ApiException.legacyBadRequest(String.join("；", errors));
        }
        return result;
    }

    /**
     * 按一个参数（或属性）定义校验并规范化单个非 null 值，规则同 {@link #validate}；设备影子的期望值校验也复用本方法，
     * 保证两处的类型与约束规则一致。
     *
     * @param def     类型与约束（min / max / decimals / enumItems）
     * @param v       非 null、非 JSON null 的值
     * @param subject 错误消息的主语，如「参数 open」「属性 valve」
     * @param errors  不合格时追加形如「主语：原因」的错误
     * @return 规范化后的值（INT/ENUM 为 Long，DOUBLE 为 Double，BOOL 为 Boolean，TEXT 为 String）；不合格返回 null
     */
    public static Object convertValue(ServiceParam def, JsonNode v, String subject, List<String> errors) {
        if (v.isContainerNode()) {
            errors.add(msg(subject, "不能是对象或数组"));
            return null;
        }
        switch (def.dataType()) {
            case BOOL:
                if (!v.isBoolean()) {
                    errors.add(msg(subject, "必须是布尔值"));
                    return null;
                }
                return v.booleanValue();
            case INT: {
                if (!v.isIntegralNumber() || !v.canConvertToLong()) {
                    errors.add(msg(subject, "必须是整数"));
                    return null;
                }
                long n = v.longValue();
                return inRange(def, subject, BigDecimal.valueOf(n), errors) ? (Object) n : null;
            }
            case DOUBLE: {
                // 1e400 会解析为 Infinity 的 DoubleNode（decimalValue() 抛异常），400 位整数是 BigIntegerNode
                // （doubleValue() 为 Infinity）；任何数值节点都要先确认能表示为有限 double
                if (!v.isNumber() || !Double.isFinite(v.doubleValue())) {
                    errors.add(msg(subject, "必须是数值"));
                    return null;
                }
                BigDecimal d = v.decimalValue();
                if (def.decimals() != null) {
                    d = d.setScale(def.decimals(), RoundingMode.HALF_UP);
                }
                double out = d.doubleValue();
                if (!Double.isFinite(out)) {
                    errors.add(msg(subject, "必须是数值"));
                    return null;
                }
                return inRange(def, subject, d, errors) ? (Object) out : null;
            }
            case ENUM: {
                if (!v.isIntegralNumber() || !v.canConvertToLong() || !isEnumValue(def, v.longValue())) {
                    errors.add(msg(subject, "必须是枚举值之一"));
                    return null;
                }
                return v.longValue();
            }
            case TEXT:
                if (!v.isTextual()) {
                    errors.add(msg(subject, "必须是文本"));
                    return null;
                }
                if (v.textValue().length() > MAX_TEXT_LENGTH) {
                    errors.add(msg(subject, "不能超过 " + MAX_TEXT_LENGTH + " 个字符"));
                    return null;
                }
                return v.textValue();
            default:
                errors.add(msg(subject, "不支持的数据类型"));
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
    private static boolean inRange(ServiceParam def, String subject, BigDecimal v, List<String> errors) {
        if (def.min() != null && v.compareTo(BigDecimal.valueOf(def.min())) < 0) {
            errors.add(msg(subject, "不能小于 " + num(def.min())));
            return false;
        }
        if (def.max() != null && v.compareTo(BigDecimal.valueOf(def.max())) > 0) {
            errors.add(msg(subject, "不能大于 " + num(def.max())));
            return false;
        }
        return true;
    }

    /** 边界值不带多余小数点，如 1 而不是 1.0。 */
    private static String num(double d) {
        return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
    }

    private static String msg(String subject, String reason) {
        return subject + "：" + reason;
    }
}
