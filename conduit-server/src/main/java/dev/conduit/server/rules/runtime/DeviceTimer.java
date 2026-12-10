package dev.conduit.server.rules.runtime;

/**
 * 槽内的一个定时器。同一（设备，处理器，实例键）至多一个，重复 schedule 会替换。
 *
 * @param fireAt 到期时刻（毫秒），必须由事件数据算出
 */
public record DeviceTimer(String deviceKey, String processorId, String instanceKey, long fireAt) {
}
