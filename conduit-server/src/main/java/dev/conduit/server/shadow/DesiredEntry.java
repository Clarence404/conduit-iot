package dev.conduit.server.shadow;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * 影子中单个属性的期望值记录（存于 device_shadow.desired 的 jsonb）。
 * <p>{@code batchJobId} 为可选字段（V0.4-A3）：旧数据没有该字段时读为 null；为 null 时序列化省略，
 * 单设备修改写出的 JSON 与此前形状完全一致。
 *
 * @param value      期望值（按属性类型的 JSON 值）
 * @param updatedAt  最近一次修改该属性的时间（毫秒）
 * @param updatedBy  修改人用户名快照；批量任务写入时为「用户名（批量 #id）」
 * @param version    修改该属性时的文档版本，用于判断这次修改是否已被设备确认或拒绝
 * @param batchJobId 写入该值的批量任务 id；单设备修改为 null。执行器宕机恢复时据此判断本任务是否已写入
 */
public record DesiredEntry(JsonNode value, long updatedAt, String updatedBy, long version,
                           @JsonInclude(JsonInclude.Include.NON_NULL) Long batchJobId) {

    /** 单设备修改（不属于批量任务）的期望值条目。 */
    public DesiredEntry(JsonNode value, long updatedAt, String updatedBy, long version) {
        this(value, updatedAt, updatedBy, version, null);
    }
}
