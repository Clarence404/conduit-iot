package dev.conduit.server.device;

import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 设备的连接参数（V0.8-D）：地址与端口由部署配置给出，前端不再写死。 */
@RestController
@Tag(name = "设备")
public class DeviceConnectionController {

    /**
     * 连接参数。
     *
     * @param host      MQTT 地址；null 表示与网页同一主机，由前端取当前主机名
     * @param port      明文端口；null 表示部署方已关闭
     * @param tlsPort   加密端口；null 表示没有启用加密
     * @param coapPort  CoAP 端口（V1.1-D）；null 表示部署方没有打开 CoAP
     * @param coapTlsPort CoAP 加密端口；null 表示没有启用加密
     */
    public record ConnectionView(String host, Integer port, Integer tlsPort, Integer coapPort, Integer coapTlsPort) {
    }

    private final DeviceService devices;
    private final ConnectionView view;

    public DeviceConnectionController(DeviceService devices,
                                      @Value("${conduit.mqtt.public-host:}") String host,
                                      @Value("${conduit.mqtt.public-port:}") String port,
                                      @Value("${conduit.mqtt.public-tls-port:}") String tlsPort,
                                      @Value("${conduit.coap.public-port:}") String coapPort,
                                      @Value("${conduit.coap.public-tls-port:}") String coapTlsPort) {
        this.devices = devices;
        this.view = new ConnectionView(host.isBlank() ? null : host.trim(), port(port), port(tlsPort), port(coapPort),
                coapPort.isBlank() ? null : port(coapTlsPort));
    }

    private static Integer port(String value) {
        return value.isBlank() ? null : Integer.valueOf(value.trim());
    }

    /** 取设备的连接参数；设备不存在或不在范围内抛 404。 */
    @GetMapping("/api/v1/devices/{deviceKey}/connection")
    public ConnectionView connection(@PathVariable String deviceKey) {
        devices.require(deviceKey);
        return view;
    }
}
