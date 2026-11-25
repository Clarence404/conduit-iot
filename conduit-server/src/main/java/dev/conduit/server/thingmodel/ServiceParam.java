package dev.conduit.server.thingmodel;

import java.util.List;

/**
 * 服务的一个输入参数（存于 product_service.input_params 的 jsonb 数组）。约束字段含义与属性相同。
 *
 * @param identifier 参数标识，服务内唯一
 * @param name       显示名称
 * @param dataType   数据类型
 * @param required   下发时是否必填
 * @param min        数值下限，可空
 * @param max        数值上限，可空
 * @param decimals   小数位数，仅 DOUBLE 使用，可空
 * @param enumItems  枚举项，仅 ENUM 使用
 * @param unit       单位，可空
 */
public record ServiceParam(String identifier, String name, DataType dataType, boolean required, Double min,
                           Double max, Integer decimals, List<EnumItem> enumItems, String unit) {
}
