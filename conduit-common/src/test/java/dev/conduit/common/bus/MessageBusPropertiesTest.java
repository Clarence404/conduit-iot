package dev.conduit.common.bus;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 总线配置在绑定时校验复制确认参数：确认数不能为负，等待时间必须为正，否则启动失败而不是运行时才出错。 */
class MessageBusPropertiesTest {

    private static MessageBusProperties props(int acks, Duration timeout) {
        return new MessageBusProperties("up", "dead", 1000, 1000, acks, timeout);
    }

    @Test
    void acceptsDefaultsAndPositiveAcks() {
        assertThatCode(() -> props(0, Duration.ofSeconds(1))).doesNotThrowAnyException();
        assertThatCode(() -> props(2, Duration.ofMillis(1))).doesNotThrowAnyException();
    }

    @Test
    void rejectsNegativeReplicaAcks() {
        assertThatThrownBy(() -> props(-1, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("replica-acks");
    }

    @Test
    void rejectsNonPositiveOrMissingTimeout() {
        assertThatThrownBy(() -> props(1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("replica-ack-timeout");
        assertThatThrownBy(() -> props(1, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> props(1, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void layoutDefaultsAndValidation() {
        MessageBusProperties p = props(0, Duration.ofSeconds(1));
        org.assertj.core.api.Assertions.assertThat(p.initialStreams()).isEqualTo(16);
        org.assertj.core.api.Assertions.assertThat(p.sealGrace()).isEqualTo(Duration.ofSeconds(30));
        org.assertj.core.api.Assertions.assertThat(p.prevRetention()).isEqualTo(Duration.ofHours(24));
        for (int bad : new int[]{0, 3, 12, 2048, -4}) {
            assertThatThrownBy(() -> new MessageBusProperties("up", "dead", 1000, 1000, 0, Duration.ofSeconds(1),
                    bad, Duration.ofSeconds(30), Duration.ofHours(24)))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("initial-streams");
        }
    }

    @Test
    void layoutRequiresDefaultStreamKey() {
        assertThatCode(() -> new MessageBusProperties(BusLayout.LEGACY_KEY, "dead", 1000, 1000, 0, Duration.ofSeconds(1))
                .requireLegacyStreamKey()).doesNotThrowAnyException();
        assertThatThrownBy(() -> props(0, Duration.ofSeconds(1)).requireLegacyStreamKey())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conduit.bus.stream-key");
    }
}
