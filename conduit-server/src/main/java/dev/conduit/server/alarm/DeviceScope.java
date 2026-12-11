package dev.conduit.server.alarm;

import java.time.ZoneId;

/**
 * 设备所在的项目、站点与站点时区（V0.5-B spec 6.2），供规则范围匹配与按日累计的「一天」边界使用。
 *
 * @param zone 站点时区，站点未配置或无法识别时为 Asia/Shanghai
 */
public record DeviceScope(long deviceId, long projectId, long siteId, ZoneId zone) {
}
