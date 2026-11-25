package dev.conduit.transport.downlink;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 下行消费配置的默认值：认领空闲必须明显大于单次发布等待 PUBACK 的时间，否则发布还在等待时条目就被别的实例认领重发。 */
class DownlinkPropertiesTest {

    @Test
    void defaultClaimIdleIsThirtySecondsAndExceedsThePublishTimeout() {
        DownlinkProperties props = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("conduit.transport.downlink", DownlinkProperties.class);

        assertThat(props.claimIdle()).isEqualTo(Duration.ofSeconds(30));
        assertThat(props.claimIdle()).isGreaterThan(DownlinkDispatcher.PUBLISH_TIMEOUT.multipliedBy(2));
    }
}
