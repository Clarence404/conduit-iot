package dev.conduit.transport.http;

import dev.conduit.transport.mqtt.SharedBatcher;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/** HTTP 上报的装配（V1.1-A）；{@code conduit.transport.http.enabled=false} 时不提供接口，请求得到 404。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "conduit.transport.http", name = "enabled", havingValue = "true", matchIfMissing = true)
public class HttpUplinkConfiguration {

    @Bean
    HttpUplinkController httpUplinkController(DeviceAuthenticator authenticator, HttpUplinkProperties props,
                                              SharedBatcher batcher, MeterRegistry meters) {
        return new HttpUplinkController(authenticator, batcher, props, Clock.systemUTC(), meters);
    }
}
