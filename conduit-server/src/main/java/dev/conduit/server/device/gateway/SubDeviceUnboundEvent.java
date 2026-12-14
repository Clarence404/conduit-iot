package dev.conduit.server.device.gateway;

/**
 * 子设备与网关的绑定被解除后（事务提交之后）发布的 Spring 事件：显式解绑、删除网关设备都会为每台子设备发布一条。
 * 消费者（V0.4-D 在线状态）据此为旧网关写一条下线，使子设备不停留在「经旧网关在线」。
 * <p>事件只携带 deviceKey，不含密钥或设备内容；子设备的身份缓存在发布之前已被清除。
 *
 * @param tenantId      子设备所属租户
 * @param childKey      子设备的 deviceKey
 * @param oldGatewayKey 解除绑定的原网关 deviceKey
 */
public record SubDeviceUnboundEvent(long tenantId, String childKey, String oldGatewayKey) {
}
