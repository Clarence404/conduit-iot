package dev.conduit.server.alarm;

import dev.conduit.server.device.Device;
import dev.conduit.server.tenant.Tenant;

import java.time.ZoneId;

/**
 * 设备所在的项目、站点与站点时区（V0.5-B spec 6.2），供规则范围匹配与按日累计的「一天」边界使用；
 * 另带设备与租户状态，供定时器回调判断是否还应开告警（定时器不经过入口的停用过滤）。
 *
 * @param zone         站点时区，站点未配置或无法识别时为 Asia/Shanghai
 * @param deviceStatus 设备状态（ENABLED / DISABLED / RETIRED）
 * @param tenantStatus 租户状态（ACTIVE / DISABLED）
 * @param name         设备名称（数据转发用），改名后最长一个缓存有效期内仍是旧名
 */
public record DeviceScope(long deviceId, long projectId, long siteId, ZoneId zone, String deviceStatus,
                          String tenantStatus, String name) {

    /** 不关心名称的映射（测试用）。 */
    public DeviceScope(long deviceId, long projectId, long siteId, ZoneId zone, String deviceStatus,
                       String tenantStatus) {
        this(deviceId, projectId, siteId, zone, deviceStatus, tenantStatus, null);
    }

    /** 启用设备、启用租户的映射（测试与只关心范围的调用方用）。 */
    public DeviceScope(long deviceId, long projectId, long siteId, ZoneId zone) {
        this(deviceId, projectId, siteId, zone, Device.ENABLED, Tenant.ACTIVE);
    }

    /** 设备启用且租户启用：只有这时定时器才可以开告警（停用、退役设备与停用租户不开）。 */
    public boolean active() {
        return Device.ENABLED.equals(deviceStatus) && Tenant.ACTIVE.equals(tenantStatus);
    }
}
