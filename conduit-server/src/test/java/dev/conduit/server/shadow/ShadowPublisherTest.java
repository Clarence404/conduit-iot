package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.gateway.DownlinkRoute;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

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
    PresenceStore presence = mock(PresenceStore.class);
    DeviceIdentityLookup identities = mock(DeviceIdentityLookup.class);
    DownlinkBus downlink = mock(DownlinkBus.class);
    ShadowPublisher publisher = new ShadowPublisher(store, downlink, new ObjectMapper(), ShadowProperties.defaults(),
            new DownlinkRouter(presence, identities));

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

    // ---- 路由（V0.4-D spec 8） ----

    @Test
    void resendAndReconnectRouteByCurrentViaGateway() throws Exception {
        when(presence.get("dk")).thenReturn(Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"))));
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(new DeviceIdentity(99L, "gw-1", 1L,
                "ENABLED", "v", "s", "gw-pk", "ACTIVE", null, null, null, null)));
        when(identities.findForDownlink("dk")).thenReturn(Optional.of(new DeviceIdentity(11L, "dk", 1L,
                "ENABLED", "v", "s", "pk", "ACTIVE", null, null, null, 99L)));
        when(store.markSent(any(Long.class), any(Long.class), any(), any())).thenReturn(true);

        assertThat(publisher.publish(row(2, 1L, NOW.minusSeconds(100), 0), "pk", "dk", Map.of(), NOW,
                ShadowPublisher.Mode.RECONNECT)).isTrue();

        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        assertThat(sent.getValue().deviceKey()).isEqualTo("dk");
        assertThat(sent.getValue().fullTopic()).isEqualTo("conduit/gw-pk/gw-1/down/sub/shadow");
        JsonNode body = new ObjectMapper().readTree(sent.getValue().payload());
        assertThat(body.fieldNames()).toIterable().containsExactly("version", "desired", "ts", "deviceKey");
        assertThat(body.get("deviceKey").asText()).isEqualTo("dk");
    }

    @Test
    void resendToChildUnboundFromOldGatewayGoesDirect() {
        when(presence.get("dk")).thenReturn(Optional.of(new Presence(true, 1L, "", PresenceStore.viaGateway("gw-1"))));
        when(identities.findForDownlink("gw-1")).thenReturn(Optional.of(new DeviceIdentity(99L, "gw-1", 1L,
                "ENABLED", "v", "s", "gw-pk", "ACTIVE", null, null, null, null)));
        when(identities.findForDownlink("dk")).thenReturn(Optional.of(new DeviceIdentity(11L, "dk", 1L,
                "ENABLED", "v", "s", "pk", "ACTIVE", null, null, null, null)));

        publish(row(2, 1L, NOW.minusSeconds(100), 0));

        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        assertThat(sent.getValue().fullTopic()).isNull();
    }

    @Test
    void directRouteKeepsEntryUnchanged() throws Exception {
        when(presence.get("dk")).thenReturn(Optional.of(new Presence(true, 1L, "")));

        publish(row(2, 1L, NOW.minusSeconds(100), 0));

        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        assertThat(sent.getValue().fullTopic()).isNull();
        assertThat(new ObjectMapper().readTree(sent.getValue().payload()).fieldNames()).toIterable()
                .containsExactly("version", "desired", "ts");
    }

    @Test
    void forceRepliesViaGetSourceNotPresence() {
        // 在线状态显示直连，但 get 来自网关：按 get 的来源回复，不读在线状态
        when(store.markSent(any(Long.class), any(Long.class), any(), any())).thenReturn(true);

        assertThat(publisher.publish(row(2, 2L, NOW.minusSeconds(60), 0), "pk", "dk", WRITABLE, NOW,
                ShadowPublisher.Mode.FORCE, DownlinkRoute.viaGateway("gw-pk", "gw-1"))).isTrue();

        ArgumentCaptor<DownlinkCommand> sent = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(sent.capture());
        assertThat(sent.getValue().fullTopic()).isEqualTo("conduit/gw-pk/gw-1/down/sub/shadow");
        verify(presence, never()).get(any());
    }

    // ---- 设备 get（FORCE）：节流与无可写属性 ----

    private static final Map<String, dev.conduit.server.thingmodel.PropertySpec> WRITABLE = Map.of("powerLimit",
            new dev.conduit.server.thingmodel.PropertySpec("powerLimit", "powerLimit",
                    dev.conduit.server.thingmodel.DataType.INT, null, null, null, null, Map.of(), true));
    private static final Map<String, dev.conduit.server.thingmodel.PropertySpec> READ_ONLY = Map.of("temp",
            new dev.conduit.server.thingmodel.PropertySpec("temp", "temp",
                    dev.conduit.server.thingmodel.DataType.DOUBLE, null, null, null, null, Map.of(), false));

    @Test
    void forceClaimsWithGetMinIntervalThreshold() {
        // 已确认的设备 get 也下发；认领阈值 = now − get-min-interval（5 秒）+ 1 毫秒：同一版本 5 秒内发过则认领失败
        DeviceShadow acked = row(2, 2L, NOW.minusSeconds(60), 3);
        acked.setAckedVersion(2L);
        when(store.markSent(any(Long.class), any(Long.class), any(), any())).thenReturn(true);

        assertThat(publisher.publish(acked, "pk", "dk", WRITABLE, NOW, ShadowPublisher.Mode.FORCE)).isTrue();

        verify(store).markSent(11L, 2L, NOW, NOW.minusSeconds(5).plusMillis(1));
        verify(downlink).publish(any());
    }

    @Test
    void forceIsThrottledWhenSameVersionWasJustSent() {
        when(store.markSent(any(Long.class), any(Long.class), any(), any())).thenReturn(false);

        assertThat(publisher.publish(row(2, 2L, NOW.minusSeconds(1), 1), "pk", "dk", WRITABLE, NOW,
                ShadowPublisher.Mode.FORCE)).isFalse();

        verify(downlink, never()).publish(any());
    }

    @Test
    void forceWithoutRowSendsVersionZeroOnlyWhenProductHasWritableProperty() {
        DeviceShadow none = new DeviceShadow();
        none.setVersion(0L);

        assertThat(publisher.publish(none, "pk", "dk", READ_ONLY, NOW, ShadowPublisher.Mode.FORCE)).isFalse();
        assertThat(publisher.publish(none, "pk", "dk", Map.of(), NOW, ShadowPublisher.Mode.FORCE)).isFalse();
        verify(downlink, never()).publish(any());

        assertThat(publisher.publish(none, "pk", "dk", WRITABLE, NOW, ShadowPublisher.Mode.FORCE)).isTrue();
        verify(downlink).publish(any());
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
        assertThatThrownBy(() -> new ShadowProperties(Duration.ZERO, 500, Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 0, Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 500, Duration.ofSeconds(-1), Duration.ofMinutes(10), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 500, Duration.ofSeconds(30), Duration.ZERO, Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 500, Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ShadowProperties(Duration.ofSeconds(10), 500, Duration.ofMinutes(5), Duration.ofMinutes(1), Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
