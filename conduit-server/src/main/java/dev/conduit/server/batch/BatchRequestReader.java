package dev.conduit.server.batch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 批量任务请求体的严格读取（V0.4-A3 spec 6.2）：请求体与其中的 record 字段（如 {@code target}）只允许 record 声明的字段，
 * 出现未知字段返回 400 {@code UNKNOWN_FIELD}，类型不符返回 400 {@code INVALID_REQUEST}。
 * <p>为什么：全局 ObjectMapper 忽略未知字段，圈选写成 {@code {"project":1}} 或 {@code {"target":…}} 拼错时都会落到
 * 「都不选 = 本租户该产品全部设备」，变成对至多 1 万台设备的全租户下发。类级 {@code @JsonIgnoreProperties(ignoreUnknown = false)}
 * 覆盖不了全局设置，所以在这里按 record 组件名做白名单检查后再转换。
 * <p>元素为 record 的 {@code List} 组件逐个元素检查（元素不是对象时 400 {@code INVALID_REQUEST}）。
 * <p>{@code payload} 等 {@link JsonNode} 类型的字段不在此检查（由 A1 / A2 校验器按物模型校验）。
 */
public final class BatchRequestReader {

    private BatchRequestReader() {
    }

    /**
     * 检查字段白名单后把请求体转成给定 record。
     *
     * @param json ObjectMapper（应用的全局实例）
     * @param body 请求体；JSON null 返回 null，由调用方按「请求体不能为空」处理
     * @param type 目标 record 类型
     * @throws ApiException 400 请求体不是对象、含未知字段或字段类型不符
     */
    public static <T extends Record> T read(ObjectMapper json, JsonNode body, Class<T> type) {
        if (body == null || body.isNull() || body.isMissingNode()) {
            return null;
        }
        check(body, type, "");
        try {
            return json.treeToValue(body, type);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "请求字段类型不符", "INVALID_REQUEST");
        }
    }

    /** 递归检查：对象中只能有 record 组件名；组件本身是 record 且值为对象时继续检查。 */
    private static void check(JsonNode node, Class<?> type, String path) {
        if (!node.isObject()) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST,
                    (path.isEmpty() ? "请求体" : path.substring(0, path.length() - 1)) + " 必须是 JSON 对象",
                    "INVALID_REQUEST");
        }
        RecordComponent[] components = type.getRecordComponents();
        Set<String> allowed = Arrays.stream(components).map(RecordComponent::getName).collect(Collectors.toSet());
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!allowed.contains(name)) {
                throw ApiException.legacy(HttpStatus.BAD_REQUEST, "未知字段: " + path + name, "UNKNOWN_FIELD");
            }
        }
        for (RecordComponent c : components) {
            JsonNode value = node.get(c.getName());
            if (value == null || value.isNull()) {
                continue;
            }
            if (c.getType().isRecord()) {
                check(value, c.getType(), path + c.getName() + ".");
            } else if (List.class.isAssignableFrom(c.getType()) && value.isArray()) {
                // List<某 record>：逐个元素检查（V0.6-A 多设备最新值的 items）
                Class<?> element = listElement(c);
                if (element != null && element.isRecord()) {
                    for (int i = 0; i < value.size(); i++) {
                        check(value.get(i), element, path + c.getName() + "[" + i + "].");
                    }
                }
            }
        }
    }

    /** List 组件的元素类型；不是带具体类型参数的 List 时为 null。 */
    private static Class<?> listElement(RecordComponent c) {
        if (c.getGenericType() instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1
                && pt.getActualTypeArguments()[0] instanceof Class<?> element) {
            return element;
        }
        return null;
    }
}
