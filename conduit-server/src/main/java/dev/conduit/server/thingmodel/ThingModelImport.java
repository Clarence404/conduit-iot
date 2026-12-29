package dev.conduit.server.thingmodel;

import dev.conduit.server.thingmodel.ThingModelDtos.PropertyRequest;
import dev.conduit.server.web.ItemErrorsException.ItemError;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 导入前校验整个文件，收集全部错误；任一错误则整体不生效。 */
final class ThingModelImport {

    private ThingModelImport() {
    }

    /**
     * 校验导入文件，返回全部错误，为空表示可导入。检查项：单个属性规则、文件内标识重复、与已有属性的数据类型冲突（类型不可改）、
     * 导入后属性总数上限（REPLACE 只数文件内的，MERGE 数已有与文件的并集）。空项（null）记为错误并继续检查其余项。
     * 计算字段按导入后的整份物模型检查公式（V0.5-C），来源不能改。
     * @param existing 产品已有的属性
     */
    static List<ItemError> validate(List<PropertyRequest> items, Map<String, FormulaRules.Item> existing, ImportMode mode) {
        List<ItemError> errors = new ArrayList<>();
        Set<String> identifiers = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            PropertyRequest item = items.get(i);
            if (item == null) {
                errors.add(new ItemError(null, PropertyRules.message("itemEmpty", i + 1)));
                continue;
            }
            String id = item.identifier();
            PropertyRules.check(item).forEach(message -> errors.add(new ItemError(id, message)));
            if (id != null && !identifiers.add(id)) {
                errors.add(new ItemError(id, PropertyRules.message("identifierDuplicate")));
            }
            DataType requested = PropertyRules.parseType(item.dataType());
            FormulaRules.Item current = id == null ? null : existing.get(id);
            if (current != null && requested != null && current.type() != requested) {
                errors.add(new ItemError(id, PropertyRules.message("dataTypeImmutable", current.type())));
            }
            if (current != null && current.expression() == null && item.expression() != null) {
                errors.add(new ItemError(id, PropertyRules.message("sourceImmutable")));
            }
        }
        int total;
        if (mode == ImportMode.REPLACE) {
            total = identifiers.size();
        } else {
            Set<String> union = new HashSet<>(existing.keySet());
            union.addAll(identifiers);
            total = union.size();
        }
        if (total > PropertyRules.MAX_PROPERTIES) {
            errors.add(new ItemError(null,
                    PropertyRules.message("tooManyProperties", total, PropertyRules.MAX_PROPERTIES)));
        }
        Map<String, FormulaRules.Item> after = mode == ImportMode.REPLACE ? new LinkedHashMap<>() : new LinkedHashMap<>(existing);
        for (PropertyRequest item : items) {
            if (item != null && item.identifier() != null) {
                FormulaRules.Item current = existing.get(item.identifier());
                String expression = item.expression() != null || current == null ? item.expression() : current.expression();
                after.put(item.identifier(), new FormulaRules.Item(PropertyRules.parseType(item.dataType()), expression));
            }
        }
        errors.addAll(FormulaRules.check(after));
        return errors;
    }

}
