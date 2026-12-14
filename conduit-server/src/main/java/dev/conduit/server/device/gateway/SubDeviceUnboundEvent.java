package dev.conduit.server.device.gateway;

import java.util.List;

/**
 * 子设备与网关的绑定被解除后（事务提交之后）发布的 Spring 事件：一次显式解绑请求、一次删除网关设备各发布<b>一条</b>；
 * 停用、退役网关设备时（终审 I2，绑定保留、{@code gatewayDeleted = false}）同样发布一条，使子设备不停留在「经该网关在线」，
 * 带本次解除的全部子设备（不是每台一条，使消费者能一次写出全部下线）。
 * 消费者（V0.4-D 在线状态，{@link GatewayPresenceCascade}）据此为旧网关写下线，使子设备不停留在「经旧网关在线」。
 * <p>事件只携带 deviceKey，不含密钥或设备内容；子设备的身份缓存在发布之前已被清除。
 *
 * @param tenantId       子设备所属租户
 * @param childKeys      本次解除绑定的子设备 deviceKey（非空）
 * @param oldGatewayKey  解除绑定的原网关 deviceKey
 * @param gatewayDeleted 是否因删除网关设备而解除（消费者据此把网关 Key 移出网关 Key 集合）
 */
public record SubDeviceUnboundEvent(long tenantId, List<String> childKeys, String oldGatewayKey,
                                    boolean gatewayDeleted) {

    public SubDeviceUnboundEvent {
        childKeys = List.copyOf(childKeys);
    }
}
