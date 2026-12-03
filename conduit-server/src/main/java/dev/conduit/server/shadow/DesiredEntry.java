package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 影子中单个属性的期望值记录（存于 device_shadow.desired 的 jsonb）。
 *
 * @param value     期望值（按属性类型的 JSON 值）
 * @param updatedAt 最近一次修改该属性的时间（毫秒）
 * @param updatedBy 修改人用户名快照
 * @param version   修改该属性时的文档版本，用于判断这次修改是否已被设备确认或拒绝
 */
public record DesiredEntry(JsonNode value, long updatedAt, String updatedBy, long version) {
}
