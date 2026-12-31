package dev.conduit.transport.coap;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * CoAP 上报的配置（前缀 conduit.transport.coap，V1.1-D）。
 *
 * @param enabled        是否接收，缺省关闭
 * @param port           不加密的 UDP 端口
 * @param tlsPort        加密（DTLS 1.2）的 UDP 端口，两个证书文件都存在时才监听
 * @param certificate    证书链（PEM）
 * @param privateKey     私钥（PEM）
 * @param maxConcurrent  同时处理的请求数上限，超出让设备稍后重发，不挤占 MQTT
 * @param publishTimeout 等待写入总线的最长时间，超时让设备原样重发
 */
@ConfigurationProperties("conduit.transport.coap")
public record CoapUplinkProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("5683") int port,
        @DefaultValue("5684") int tlsPort,
        @DefaultValue("/certs/tls.crt") String certificate,
        @DefaultValue("/certs/tls.key") String privateKey,
        @DefaultValue("256") int maxConcurrent,
        @DefaultValue("10s") Duration publishTimeout) {

    public CoapUplinkProperties {
        if (maxConcurrent < 1 || publishTimeout.toMillis() < 1) {
            throw new IllegalArgumentException(
                    "conduit.transport.coap.max-concurrent and publish-timeout must be positive");
        }
    }
}
