package dev.conduit.transport.http;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/** 设备密钥校验的装配：HTTP 与 CoAP 上报共用一个，校验结果与每秒次数因此也合在一起算。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HttpUplinkProperties.class)
public class DeviceAuthConfiguration {

    private static final Logger log = LoggerFactory.getLogger(DeviceAuthConfiguration.class);

    /** 没有配置内部令牌时无法校验密钥：启动不失败（只用 MQTT 的部署不受影响），上报一律回「稍后重试」。 */
    @Bean
    DeviceAuthenticator deviceAuthenticator(HttpUplinkProperties props) {
        DeviceVerifier verifier;
        if (props.internalToken().isBlank()) {
            log.warn("conduit.transport.http.internal-token is not set, HTTP and CoAP uploads are refused");
            verifier = (key, secret) -> {
                throw new IllegalStateException("internal token is not configured");
            };
        } else {
            verifier = new ServerDeviceVerifier(props);
        }
        return new DeviceAuthenticator(verifier, props, Clock.systemUTC());
    }
}
