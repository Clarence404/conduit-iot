package dev.conduit.server.alarm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.web.ApiException;

import java.util.Iterator;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 规则类型参数（V0.5-B spec 3.2～3.4）。三种类型各一个 record，以 jsonb 存入 {@code alarm_rule.params}，
 * 字段名即 record 组件名（接口请求体的 {@code params} 同一布局），与类型无关地不带类型标记，类型由规则的 {@code type} 决定。
 * <p>{@link #parse} 既用于接口校验（传入属性类型，检查比较符与取值类型的约束），也用于从库读回（属性类型为 null，只检查结构）。
 */
public sealed interface RuleParams {

    /** 比较符：大于、大于等于、小于、小于等于、等于、不等于。 */
    enum Comparator { GT, GE, LT, LE, EQ, NE }

    /** 按日累计的算法：当天每条上报值求和，或属性本身就是设备当天的累计量（取当天 ts 最大的一条）。 */
    enum Method { SUM, DEVICE_TOTAL }

    /** 比较方向：超过上限、低于下限。 */
    enum Direction { ABOVE, BELOW }

    /** 持续时间与离线分钟数的上限（一天）。 */
    int MAX_MINUTES = 1440;

    /**
     * 阈值持续：属性满足比较条件并持续 {@code durationMinutes} 分钟（0 = 一满足即开）后开告警，不满足持续
     * {@code recoverMinutes} 分钟后恢复。{@code value} 保持为 JSON 值：DOUBLE / INT 为数字，BOOL 为布尔，ENUM 为整数，
     * 由处理器按属性类型比较。
     */
    record ThresholdParams(String property, Comparator op, JsonNode value, int durationMinutes, int recoverMinutes)
            implements RuleParams {
    }

    /** 离线超时：下线事件之后过 {@code offlineMinutes} 分钟（1～1440）仍未上线则开告警。 */
    record OfflineParams(int offlineMinutes) implements RuleParams {
    }

    /** 按日累计：属性（DOUBLE / INT）按算法得到当日值，与限值按方向比较。 */
    record DailyParams(String property, Method method, Direction direction, double limit) implements RuleParams {
    }

    /** 属性标识的格式（同物模型）。 */
    Pattern IDENTIFIER = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,63}$");

    /** 序列化为存库的 JSON 对象。 */
    default ObjectNode toJson(ObjectMapper json) {
        ObjectNode out = json.createObjectNode();
        switch (this) {
            case ThresholdParams t -> {
                out.put("property", t.property());
                out.put("op", t.op().name());
                out.set("value", t.value());
                out.put("durationMinutes", t.durationMinutes());
                out.put("recoverMinutes", t.recoverMinutes());
            }
            case OfflineParams o -> out.put("offlineMinutes", o.offlineMinutes());
            case DailyParams d -> {
                out.put("property", d.property());
                out.put("method", d.method().name());
                out.put("direction", d.direction().name());
                out.put("limit", d.limit());
            }
        }
        return out;
    }

    /** 规则引用的物模型属性标识；阈值与按日累计由 record 组件覆盖，离线规则没有属性，返回 null。 */
    default String property() {
        return null;
    }

    /**
     * 解析并校验类型参数。
     *
     * @param type         规则类型
     * @param json         参数对象
     * @param propertyType 属性在物模型中的类型；离线规则忽略，null 表示不检查与属性类型相关的约束（从库读回时）
     * @throws ApiException 400 {@code UNKNOWN_FIELD}（出现未声明的字段，避免拼错的字段被静默忽略）、
     *                      400 {@code INVALID_RULE_PARAMS}（缺字段、取值越界、比较符与属性类型不符、取值类型不符）
     */
    static RuleParams parse(RuleType type, JsonNode json, DataType propertyType) {
        if (json == null || !json.isObject()) {
            throw ApiException.badRequest("INVALID_RULE_PARAMS", "notObject");
        }
        return switch (type) {
            case THRESHOLD -> threshold(json, propertyType);
            case OFFLINE -> offline(json);
            case DAILY -> daily(json, propertyType);
        };
    }

    private static ThresholdParams threshold(JsonNode json, DataType propertyType) {
        onlyFields(json, Set.of("property", "op", "value", "durationMinutes", "recoverMinutes"));
        String property = property(json);
        Comparator op = enumValue(json, "op", Comparator.class);
        JsonNode value = json.get("value");
        if (value == null || value.isNull()) {
            throw ApiException.badRequest("INVALID_RULE_PARAMS", "valueMissing");
        }
        int duration = minutes(json, "durationMinutes", 0, 0);
        int recover = minutes(json, "recoverMinutes", 0, 0);
        if (propertyType == null) {
            if (!value.isNumber() && !value.isBoolean()) {
                throw ApiException.badRequest("INVALID_RULE_PARAMS", "valueType");
            }
        } else {
            switch (propertyType) {
                case DOUBLE, INT -> {
                    if (!value.isNumber()) {
                        throw ApiException.badRequest("INVALID_RULE_PARAMS", "numberValueRequired");
                    }
                }
                case BOOL -> {
                    if (!value.isBoolean()) {
                        throw ApiException.badRequest("INVALID_RULE_PARAMS", "boolValueRequired");
                    }
                    eqNeOnly(op);
                }
                case ENUM -> {
                    if (!value.isIntegralNumber()) {
                        throw ApiException.badRequest("INVALID_RULE_PARAMS", "enumValueRequired");
                    }
                    eqNeOnly(op);
                }
                case TEXT -> throw ApiException.badRequest("INVALID_RULE_PARAMS", "textUnsupported");
            }
        }
        return new ThresholdParams(property, op, value, duration, recover);
    }

    private static OfflineParams offline(JsonNode json) {
        onlyFields(json, Set.of("offlineMinutes"));
        return new OfflineParams(minutes(json, "offlineMinutes", 1, -1));
    }

    private static DailyParams daily(JsonNode json, DataType propertyType) {
        onlyFields(json, Set.of("property", "method", "direction", "limit"));
        String property = property(json);
        Method method = enumValue(json, "method", Method.class);
        Direction direction = enumValue(json, "direction", Direction.class);
        JsonNode limit = json.get("limit");
        if (limit == null || !limit.isNumber() || !Double.isFinite(limit.asDouble())) {
            throw ApiException.badRequest("INVALID_RULE_PARAMS", "limitNumber");
        }
        if (propertyType != null && propertyType != DataType.DOUBLE && propertyType != DataType.INT) {
            throw ApiException.badRequest("INVALID_RULE_PARAMS", "dailyNumericOnly");
        }
        return new DailyParams(property, method, direction, limit.asDouble());
    }

    private static void eqNeOnly(Comparator op) {
        if (op != Comparator.EQ && op != Comparator.NE) {
            throw ApiException.badRequest("INVALID_RULE_PARAMS", "eqNeOnly");
        }
    }

    private static String property(JsonNode json) {
        JsonNode p = json.get("property");
        if (p == null || !p.isTextual() || !IDENTIFIER.matcher(p.asText()).matches()) {
            throw ApiException.badRequest("INVALID_RULE_PARAMS", "propertyIdentifier");
        }
        return p.asText();
    }

    private static <E extends Enum<E>> E enumValue(JsonNode json, String field, Class<E> type) {
        JsonNode n = json.get(field);
        if (n != null && n.isTextual()) {
            for (E e : type.getEnumConstants()) {
                if (e.name().equals(n.asText())) {
                    return e;
                }
            }
        }
        throw ApiException.badRequest("INVALID_RULE_PARAMS", "fieldValue", field);
    }

    /**
     * 读整数分钟。字段缺省时 {@code missing} ≥ 0 取该默认值，否则（-1）算缺字段；取值须是整数且在 [min, 1440]。
     */
    private static int minutes(JsonNode json, String field, int min, int missing) {
        JsonNode n = json.get(field);
        if (n == null || n.isNull()) {
            if (missing >= 0) {
                return missing;
            }
            throw ApiException.badRequest("INVALID_RULE_PARAMS", "fieldMissing", field);
        }
        if (!n.isIntegralNumber() || !n.canConvertToInt() || n.asInt() < min || n.asInt() > MAX_MINUTES) {
            throw ApiException.badRequest("INVALID_RULE_PARAMS", "minutesRange", field, min, MAX_MINUTES);
        }
        return n.asInt();
    }

    private static void onlyFields(JsonNode json, Set<String> allowed) {
        for (Iterator<String> it = json.fieldNames(); it.hasNext(); ) {
            String name = it.next();
            if (!allowed.contains(name)) {
                throw ApiException.badRequest("UNKNOWN_FIELD", null, "params." + name);
            }
        }
    }
}
