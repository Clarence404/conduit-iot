package dev.conduit.transport.coap;

import dev.conduit.transport.http.DeviceAuthenticator;
import dev.conduit.transport.mqtt.SharedBatcher;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** CoAP 上报的装配（V1.1-D），缺省不启用。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CoapUplinkProperties.class)
@ConditionalOnProperty(prefix = "conduit.transport.coap", name = "enabled", havingValue = "true")
public class CoapUplinkConfiguration {

    @Bean
    CoapUplinkServer coapUplinkServer(CoapUplinkProperties props, DeviceAuthenticator authenticator,
                                      SharedBatcher batcher, MeterRegistry meters) {
        return new CoapUplinkServer(props, authenticator, batcher, meters);
    }
}
