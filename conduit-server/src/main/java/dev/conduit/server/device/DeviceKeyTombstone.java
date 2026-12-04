package dev.conduit.server.device;

import java.time.OffsetDateTime;

/**
 * 已删除退役设备的 Key 保留记录（表 device_key_tombstone，平台级、无 tenant_id 过滤）：保证退役设备的 Key 永不复用。
 *
 * @param deviceKey 被保留的设备 Key（主键）
 * @param tenantId  原所属租户
 * @param retiredAt 退役时刻
 * @param deletedAt 删除时刻
 */
public record DeviceKeyTombstone(String deviceKey, long tenantId, OffsetDateTime retiredAt, OffsetDateTime deletedAt) {
}
