package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBus;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 非强制下发的认领阈值：同一版本按退避且比较读到的 last_sent_at（两个清扫实例时钟略有先后也只有一个认领成功）；
 * 新版本以读到的 last_sent_at 为比较值。另测退避配置的计算与校验。
 */
class ShadowPublisherTest {

    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");

    ShadowStore store = mock(ShadowStore.class);
    DownlinkBus downlink = mock(DownlinkBus.class);
    ShadowPublisher publisher = new ShadowPublisher(store, downlink, new ObjectMapper(), ShadowProperties.defaults());

    private static DeviceShadow row(long version, Long lastSentVersion, Instant lastSentAt, int attempts) {
        DeviceShadow s = new DeviceShadow();
        s.setDeviceId(11L);
        s.setVersion(version);
        s.setAckedVersion(0L);
        s.setLastSentVersion(lastSentVersion);
        s.setLastSentAt(lastSentAt == null ? null : OffsetDateTime.ofInstant(lastSentAt, ZoneOffset.UTC));
        s.setSendAttempts(attempts);
        s.setDesired(new LinkedHashMap<>());
        return s;
    }

    private boolean publish(DeviceShadow s) {
        when(store.markSent(any(Long.class), any(Long.class), any(), any())).thenReturn(true);
        return publisher.publish(s, "pk", "dk", Map.of(), NOW, false);
    }

    @Test
    void sameVersionDueUsesObservedLastSentAtAsCompareValue() {
        Instant observed = NOW.minusSeconds(100);
        publish(row(2, 2L, observed, 1));
        verify(store).markSent(11L, 2L, NOW, observed.plusNanos(1_000));
    }

    @Test
    void sameVersionNotDueUsesBackoffThreshold() {
        publish(row(2, 2L, NOW.minusSeconds(10), 1));
        verify(store).markSent(11L, 2L, NOW, NOW.minusSeconds(30).plusMillis(1));
    }

    @Test
    void newVersionComparesWithObservedLastSentAt() {
        Instant observed = NOW.minusSeconds(3);
        publish(row(3, 2L, observed, 4));
        verify(store).markSent(11L, 3L, NOW, observed.plusNanos(1_000));
    }

    @Test
    void reconnectIgnoresBackoffButComparesObservedLastSentAt() {
        // 同一版本 5 秒前刚发过（退避 30 秒内）：上线触发仍认领，只要 last_sent_at 仍是读到的值
        Instant observed = NOW.minusSeconds(5);
        when(store.markSent(any(Long.class), any(Long.class), any(), any())).thenReturn(true);
        assertThat(publisher.publish(row(2, 2L, observed, 6), "pk", "dk", Map.of(), NOW,
                ShadowPublisher.Mode.RECONNECT)).isTrue();
        verify(store).markSent(11L, 2L, NOW, observed.plusNanos(1_000));
        verify(downlink).publish(any());
    }

    @Test
    void reconnectLosingTheClaimDoesNotPublish() {
        when(store.markSent(any(Long.class), any(Long.class), any(), any())).thenReturn(false);
        assertThat(publisher.publish(row(2, 2L, NOW.minusSeconds(5), 1), "pk", "dk", Map.of(), NOW,
                ShadowPublisher.Mode.RECONNECT)).isFalse();
        verify(downlink, never()).publish(any());
    }

    @Test
    void reconnectSkipsAckedAndRejected() {
        DeviceShadow acked = row(2, null, null, 0);
        acked.setAckedVersion(2L);
        DeviceShadow rejected = row(2, null, null, 0);
        rejected.setRejectedVersion(2L);
        assertThat(publisher.publish(acked, "pk", "dk", Map.of(), NOW, ShadowPublisher.Mode.RECONNECT)).isFalse();
        assertThat(publisher.publish(rejected, "pk", "dk", Map.of(), NOW, ShadowPublisher.Mode.RECONNECT)).isFalse();
        verify(store, never()).markSent(any(Long.class), any(Long.class), any(), any());
    }

    @Test
    void neverSentUsesEpoch() {
        publish(row(1, null, null, 0));
        verify(store).markSent(11L, 1L, NOW, Instant.EPOCH);
    }

    @Test
    void ackedOrRejectedCurrentVersionIsNotPublished() {
        DeviceShadow acked = row(2, null, null, 0);
        acked.setAckedVersion(2L);
        assertThat(publisher.publish(acked, "pk", "dk", Map.of(), NOW, false)).isFalse();
        DeviceShadow rejected = row(2, null, null, 0);
        rejected.setRejectedVersion(2L);
        assertThat(publisher.publish(rejected, "pk", "dk", Map.of(), NOW, false)).isFalse();
        verify(downlink, never()).publish(any());
    }

    @Test
    void backoffDoublesAndCaps() {
        ShadowProperties p = ShadowProperties.defaults();
        assertThat(p.backoff(0)).isEqualTo(Duration.ofSeconds(30));
        assertThat(p.backoff(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(p.backoff(2)).isEqualTo(Duration.ofSeconds(60));
        assertThat(p.backoff(5)).isEqualTo(Duration.ofSeconds(480));
        assertThat(p.backoff(6)).isEqualTo(Duration.ofMinutes(10));
        assertThat(p.backoff(Integer.MAX_VALUE)).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void nonPositivePropertiesFailStartup() {
        assertThatThrownBy(() -> new ShadowProperties(Duration.ZERO, 500, Duration.ofSeconds(30), Duration.ofMinutes(10)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 0, Duration.ofSeconds(30), Duration.ofMinutes(10)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 500, Duration.ofSeconds(-1), Duration.ofMinutes(10)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 500, Duration.ofSeconds(30), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 500, Duration.ofMinutes(5), Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
