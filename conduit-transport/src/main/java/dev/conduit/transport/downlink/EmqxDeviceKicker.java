package dev.conduit.transport.downlink;

import dev.conduit.transport.monitor.EmqxRest;
import dev.conduit.transport.monitor.SessionMonitorProperties;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.util.List;

/**
 * 经 EMQX 的 {@code POST /api/v5/clients/kickout/bulk} 批量断开设备。设备的 clientId 就是 deviceKey；
 * 没有连接的 clientId 由 EMQX 忽略（实测 5.8.9 与 5.10.5 都返回 204）。接口密钥须为管理员角色，只读角色返回 403。
 */
public class EmqxDeviceKicker implements DeviceKicker {

    private final RestClient client;

    /** 地址与密钥沿用会话监控的配置。 */
    public EmqxDeviceKicker(SessionMonitorProperties props) {
        this.client = EmqxRest.client(props);
    }

    @Override
    public void kick(List<String> deviceKeys) {
        client.post().uri("/api/v5/clients/kickout/bulk").contentType(MediaType.APPLICATION_JSON)
                .body(deviceKeys).retrieve().toBodilessEntity();
    }
}
