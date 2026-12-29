package dev.conduit.transport.http;

import dev.conduit.transport.mqtt.SharedBatcher;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/** HTTP 上报的装配（V1.1-A）；{@code conduit.transport.http.enabled=false} 时不提供接口，请求得到 404。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HttpUplinkProperties.class)
@ConditionalOnProperty(prefix = "conduit.transport.http", name = "enabled", havingValue = "true", matchIfMissing = true)
public class HttpUplinkConfiguration {

    private static final Logger log = LoggerFactory.getLogger(HttpUplinkConfiguration.class);

    /** 没有配置内部令牌时无法校验密钥：启动不失败（只用 MQTT 的部署不受影响），HTTP 上报一律回 503。 */
    @Bean
    HttpUplinkController httpUplinkController(HttpUplinkProperties props, SharedBatcher batcher, MeterRegistry meters) {
        DeviceVerifier verifier;
        if (props.internalToken().isBlank()) {
            log.warn("conduit.transport.http.internal-token is not set, HTTP uploads are refused with 503");
            verifier = (key, secret) -> {
                throw new IllegalStateException("internal token is not configured");
            };
        } else {
            verifier = new ServerDeviceVerifier(props);
        }
        return new HttpUplinkController(new DeviceAuthenticator(verifier, props, Clock.systemUTC()), batcher, props,
                Clock.systemUTC(), meters);
    }
}
