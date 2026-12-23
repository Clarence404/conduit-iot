package dev.conduit.server.apikey;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** API 密钥配置 conduit.api.*（V0.7-A）：缺省值、启动校验与单把密钥限流上限。 */
class ApiKeyPropertiesTest {

    private static ApiKeyProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("conduit.api", ApiKeyProperties.class);
    }

    @Test
    void defaults() {
        ApiKeyProperties p = bind(Map.of());
        assertThat(p.tenantRateLimit()).isEqualTo(200);
        assertThat(p.defaultRateLimit()).isEqualTo(20);
        assertThat(p.audit().queueCapacity()).isEqualTo(10000);
        assertThat(p.audit().retention()).isEqualTo(Duration.ofDays(30));
        assertThat(p.audit().flushInterval()).isEqualTo(Duration.ofSeconds(1));
        assertThat(p.audit().batchSize()).isEqualTo(500);
        assertThat(p.maxRateLimit()).isEqualTo(200);
    }

    @Test
    void nonPositiveValuesFail() {
        for (String key : new String[]{"tenant-rate-limit", "default-rate-limit", "audit.queue-capacity",
                "audit.retention", "audit.flush-interval", "audit.batch-size"}) {
            for (String value : new String[]{"0", "-1"}) {
                assertThatThrownBy(() -> bind(Map.of("conduit.api." + key, value)))
                        .as(key + "=" + value).hasRootCauseInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    @Test
    void maxRateLimitIsCappedByTenantLimitAndThousand() {
        assertThat(bind(Map.of("conduit.api.tenant-rate-limit", "50")).maxRateLimit()).isEqualTo(50);
        assertThat(bind(Map.of("conduit.api.tenant-rate-limit", "5000")).maxRateLimit()).isEqualTo(1000);
    }
}
