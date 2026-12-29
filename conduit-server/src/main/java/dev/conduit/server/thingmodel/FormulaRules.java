package dev.conduit.server.thingmodel;

import dev.conduit.server.web.ItemErrorsException.ItemError;
import dev.conduit.server.web.LocalizedMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 计算字段与其他属性之间的校验（V0.5-C），新增、修改、导入与删除共用：都按改完之后的整份物模型检查。 */
final class FormulaRules {

    /** 每个产品最多几个计算字段。 */
    static final int MAX_COMPUTED = 20;

    /**
     * 校验所需的属性信息。
     *
     * @param expression 公式；null 为设备上报
     */
    record Item(DataType type, String expression) {
        static Item of(ProductProperty p) {
            return new Item(p.getDataType(), p.getExpression());
        }
    }

    private FormulaRules() {
    }

    /** 返回全部错误：公式写法、引用的属性不存在或不能用、结果类型、个数上限。 */
    static List<ItemError> check(Map<String, Item> model) {
        List<ItemError> errors = new ArrayList<>();
        int computed = 0;
        for (Map.Entry<String, Item> e : model.entrySet()) {
            if (e.getValue().expression() == null) {
                continue;
            }
            computed++;
            checkOne(e.getKey(), e.getValue(), model).forEach(m -> errors.add(new ItemError(e.getKey(), m)));
        }
        if (computed > MAX_COMPUTED) {
            errors.add(new ItemError(null, PropertyRules.message("tooManyComputed", MAX_COMPUTED)));
        }
        return errors;
    }

    /** 只检查一个公式。 */
    static List<LocalizedMessage> checkOne(String id, Item item, Map<String, Item> model) {
        List<LocalizedMessage> errors = new ArrayList<>();
        if (item.type() != null && item.type() != DataType.DOUBLE) {
            errors.add(PropertyRules.message("computedType"));
        }
        Formula formula;
        try {
            formula = Formula.parse(item.expression());
        } catch (Formula.SyntaxException e) {
            errors.add(PropertyRules.message(e.variant, e.args));
            return errors;
        }
        for (String v : formula.variables()) {
            Item used = model.get(v);
            if (used == null) {
                errors.add(PropertyRules.message("formulaUnknownProperty", v));
            } else if (v.equals(id) || used.expression() != null) {
                errors.add(PropertyRules.message("formulaUsesComputed", v));
            } else if (used.type() == DataType.TEXT) {
                errors.add(PropertyRules.message("formulaUsesText", v));
            }
        }
        return errors;
    }

    /** 用到某个属性的计算字段。 */
    static List<String> usedBy(String identifier, Map<String, Item> model) {
        return model.entrySet().stream().filter(e -> e.getValue().expression() != null
                && Formula.stored(e.getValue().expression()).variables().contains(identifier)).map(Map.Entry::getKey).toList();
    }
}
