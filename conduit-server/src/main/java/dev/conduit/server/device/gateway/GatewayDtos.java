package dev.conduit.server.device.gateway;

import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/**
 * 网关子设备接口的请求与响应对象集合（V0.4-D）。
 */
public final class GatewayDtos {

    private GatewayDtos() {
    }

    /**
     * 绑定 / 解绑请求：一批子设备的 deviceKey。数量上限（每台网关 200 台子设备）在服务层判断，
     * 超过返回 400 TOO_MANY_SUB_DEVICES。
     */
    public record SubDevicesRequest(@NotEmpty(message = "{validation.notEmpty}") List<String> deviceKeys) {
    }

    /** 绑定结果：本次新绑定的台数（已绑定在该网关的子设备是空操作，不计入）。 */
    public record BindResult(int bound) {
    }

    /** 解绑结果：本次实际解除的台数（原本不在该网关下的设备不计入）。 */
    public record UnbindResult(int unbound) {
    }
}
