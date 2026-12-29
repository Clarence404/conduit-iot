package dev.conduit.server.thingmodel;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 物模型接口的请求与响应对象集合。
 */
public final class ThingModelDtos {

    private ThingModelDtos() {
    }

    /** value 用 Number 接收，才能区分 1 与 1.5（Long 会把 1.5 截断为 1）。 */
    public record EnumItemRequest(Number value, String label) {
    }

    /**
     * 新增、修改、导入共用；dataType 用字符串接收，非法值作为校验错误返回而不是解析失败。
     * writable 为 null 时：新增按 false，修改与导入合并保持原值。
     * expression 为计算字段的公式（V0.5-C）：新增时为 null 即设备上报；修改与导入合并时为 null 保持原值。
     */
    public record PropertyRequest(String identifier, String name, String dataType, String unit,
                                  Double minValue, Double maxValue, Integer decimals,
                                  List<EnumItemRequest> enumItems, String description, Boolean writable,
                                  String expression) {

        /** 兼容旧调用：设备上报的属性。 */
        public PropertyRequest(String identifier, String name, String dataType, String unit,
                               Double minValue, Double maxValue, Integer decimals,
                               List<EnumItemRequest> enumItems, String description, Boolean writable) {
            this(identifier, name, dataType, unit, minValue, maxValue, decimals, enumItems, description, writable, null);
        }

        /** 兼容旧调用：不指定可写标记。 */
        public PropertyRequest(String identifier, String name, String dataType, String unit,
                               Double minValue, Double maxValue, Integer decimals,
                               List<EnumItemRequest> enumItems, String description) {
            this(identifier, name, dataType, unit, minValue, maxValue, decimals, enumItems, description, null);
        }

        /**
         * 复制一份并替换标识（修改属性时以路径参数为准）。
         */
        PropertyRequest withIdentifier(String id) {
            return new PropertyRequest(id, name, dataType, unit, minValue, maxValue, decimals, enumItems, description,
                    writable, expression);
        }

        /** 导出格式：11 个可编辑字段（含可写标记与公式）。 */
        public static PropertyRequest of(ProductProperty p) {
            List<EnumItemRequest> items = p.getEnumItems() == null ? null
                    : p.getEnumItems().stream().map(i -> new EnumItemRequest(i.value(), i.label())).toList();
            return new PropertyRequest(p.getIdentifier(), p.getName(), p.getDataType().name(), p.getUnit(),
                    p.getMinValue(), p.getMaxValue(), p.getDecimals(), items, p.getDescription(),
                    Boolean.TRUE.equals(p.getWritable()), p.getExpression());
        }
    }

    /**
     * 物模型导入/导出文档，properties 为属性列表。
     */
    public record ThingModelDocument(List<PropertyRequest> properties) {
    }

    /**
     * 属性的响应视图（含创建、更新时间）。
     */
    public record PropertyView(String identifier, String name, DataType dataType, String unit,
                               Double minValue, Double maxValue, Integer decimals, List<EnumItem> enumItems,
                               String description, boolean writable, String expression, OffsetDateTime createdAt,
                               OffsetDateTime updatedAt) {

        static PropertyView of(ProductProperty p) {
            return new PropertyView(p.getIdentifier(), p.getName(), p.getDataType(), p.getUnit(), p.getMinValue(),
                    p.getMaxValue(), p.getDecimals(), p.getEnumItems(), p.getDescription(),
                    Boolean.TRUE.equals(p.getWritable()), p.getExpression(), p.getCreatedAt(), p.getUpdatedAt());
        }
    }

    /** 服务输入参数请求；dataType 用字符串接收，非法值作为校验错误返回。required 缺省为 true。 */
    public record ServiceParamRequest(String identifier, String name, String dataType, Boolean required,
                                      Double min, Double max, Integer decimals,
                                      List<EnumItemRequest> enumItems, String unit) {
    }

    /** 服务定义的新增、修改请求；timeoutSeconds 缺省 10。 */
    public record ServiceRequest(String identifier, String name, String description,
                                 List<ServiceParamRequest> inputParams, Integer timeoutSeconds) {

        /** 复制一份并替换标识（修改服务时以路径参数为准）。 */
        ServiceRequest withIdentifier(String id) {
            return new ServiceRequest(id, name, description, inputParams, timeoutSeconds);
        }

        /** 导出格式：全部可编辑字段，可直接用来新增或修改。 */
        public static ServiceRequest of(ServiceDefinition s) {
            List<ServiceParamRequest> params = s.getInputParams() == null ? List.of() : s.getInputParams().stream()
                    .map(p -> new ServiceParamRequest(p.identifier(), p.name(), p.dataType().name(), p.required(),
                            p.min(), p.max(), p.decimals(), p.enumItems() == null ? null : p.enumItems().stream()
                            .map(i -> new EnumItemRequest(i.value(), i.label())).toList(), p.unit())).toList();
            return new ServiceRequest(s.getIdentifier(), s.getName(), s.getDescription(), params,
                    s.getTimeoutSeconds());
        }
    }

    /** 服务定义的响应视图。 */
    public record ServiceView(String identifier, String name, String description, List<ServiceParam> inputParams,
                              int timeoutSeconds, OffsetDateTime createdAt, OffsetDateTime updatedAt) {

        static ServiceView of(ServiceDefinition s) {
            return new ServiceView(s.getIdentifier(), s.getName(), s.getDescription(), s.getInputParams(),
                    s.getTimeoutSeconds(), s.getCreatedAt(), s.getUpdatedAt());
        }
    }
}
