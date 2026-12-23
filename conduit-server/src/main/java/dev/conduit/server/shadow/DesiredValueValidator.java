package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.command.CommandParamValidator;
import dev.conduit.server.thingmodel.EnumItem;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ServiceParam;
import dev.conduit.server.web.LocalizedMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 期望值校验：把属性定义转成指令参数定义，委托 {@link CommandParamValidator#convertValue} 按同一套规则
 * （类型、上下限、小数位舍入、枚举项、TEXT 长度）校验并规范化，不另写一份类型与范围逻辑。
 */
final class DesiredValueValidator {

    private static final ObjectMapper JSON = new ObjectMapper();

    private DesiredValueValidator() {
    }

    /**
     * 校验并规范化一个期望值。
     *
     * @param spec   属性定义（调用方已确认存在且可写）
     * @param value  非 null、非 JSON null 的值
     * @param errors 不合格时追加形如「属性 valve：必须是枚举值之一」的说明（目录键 message.desiredValue.*）
     * @return 规范化后的 JSON 值（DOUBLE 已按小数位舍入）；不合格返回 null
     */
    static JsonNode validate(PropertySpec spec, JsonNode value, List<LocalizedMessage> errors) {
        Object normalized = CommandParamValidator.convertValue(param(spec), value,
                CommandParamValidator.Subject.PROPERTY, errors);
        return normalized == null ? null : JSON.valueToTree(normalized);
    }

    /** 属性定义 → 等价的指令参数定义（必填与否在期望值场景无意义，取 false）。 */
    private static ServiceParam param(PropertySpec spec) {
        List<EnumItem> items = new ArrayList<>();
        if (spec.enumLabels() != null) {
            spec.enumLabels().forEach((v, label) -> items.add(new EnumItem(v, label)));
        }
        return new ServiceParam(spec.identifier(), spec.name(), spec.dataType(), false, spec.minValue(),
                spec.maxValue(), spec.decimals(), items, spec.unit());
    }
}
