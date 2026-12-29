package dev.conduit.server.thingmodel;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 流水线与最新值接口使用的属性定义快照（不可变）。
 *
 * @param formula 计算字段的公式；null 为设备上报
 */
public record PropertySpec(String identifier, String name, DataType dataType, String unit,
                           Double minValue, Double maxValue, Integer decimals, Map<Long, String> enumLabels,
                           boolean writable, Formula formula) {

    /** 设备上报的属性。 */
    public PropertySpec(String identifier, String name, DataType dataType, String unit, Double minValue, Double maxValue,
                        Integer decimals, Map<Long, String> enumLabels, boolean writable) {
        this(identifier, name, dataType, unit, minValue, maxValue, decimals, enumLabels, writable, null);
    }

    /** 兼容旧调用：属性不可写。 */
    public PropertySpec(String identifier, String name, DataType dataType, String unit,
                        Double minValue, Double maxValue, Integer decimals, Map<Long, String> enumLabels) {
        this(identifier, name, dataType, unit, minValue, maxValue, decimals, enumLabels, false);
    }

    /**
     * 由数据库实体生成快照；enumLabels 以枚举值为键、保持枚举项顺序，且不可修改。
     */
    public static PropertySpec of(ProductProperty p) {
        Map<Long, String> labels = new LinkedHashMap<>();
        if (p.getEnumItems() != null) {
            p.getEnumItems().forEach(item -> labels.put(item.value(), item.label()));
        }
        return new PropertySpec(p.getIdentifier(), p.getName(), p.getDataType(), p.getUnit(), p.getMinValue(),
                p.getMaxValue(), p.getDecimals(), Collections.unmodifiableMap(labels),
                Boolean.TRUE.equals(p.getWritable()), p.getExpression() == null ? null : Formula.stored(p.getExpression()));
    }
}
