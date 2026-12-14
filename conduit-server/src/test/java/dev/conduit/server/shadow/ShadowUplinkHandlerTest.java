package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.IntNode;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 流水线影子处理：确认 / 拒绝、版本超前进死信、get 强制下发（含无影子行）、上线补发只记 WARN 不抛。 */
class ShadowUplinkHandlerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");

    DeviceMapper devices = mock(DeviceMapper.class);
    ShadowStore store = mock(ShadowStore.class);
    PresenceStore presence = mock(PresenceStore.class);
    DeviceIdentityLookup identities = mock(DeviceIdentityLookup.class);
    DownlinkBus downlink = mock(DownlinkBus.class);
    ThingModelCache thingModels = mock(ThingModelCache.class);
    ShadowUplinkHandler handler;

    @BeforeEach
    void setUp() {
        ShadowPublisher publisher = new ShadowPublisher(store, downlink, JSON, ShadowProperties.defaults(),
                new DownlinkRouter(presence, identities));
        handler = new ShadowUplinkHandler(devices, store, publisher, thingModels, Clock.fixed(NOW, ZoneOffset.UTC));
        Device d = new Device();
        d.setId(11L);
        d.setTenantId(7L);
        d.setDeviceKey("dk1");
        when(devices.selectOne(any())).thenReturn(d);
        Map<String, PropertySpec> model = new LinkedHashMap<>();
        model.put("powerLimit", writable("powerLimit"));
        when(thingModels.find("pk1")).thenReturn(Optional.of(new ProductProfile("standard-json", model)));
    }

    private static PropertySpec writable(String id) {
        return new PropertySpec(id, id, DataType.INT, null, null, null, null, Map.of(), true);
    }

    private static DeviceShadow shadow(long version, long acked) {
        DeviceShadow s = new DeviceShadow();
        s.setDeviceId(11L);
        s.setTenantId(7L);
        s.setVersion(version);
        s.setAckedVersion(acked);
        s.setSendAttempts(0);
        Map<String, DesiredEntry> desired = new LinkedHashMap<>();
        desired.put("powerLimit", new DesiredEntry(IntNode.valueOf(60), 1L, "admin", version));
        s.setDesired(desired);
        return s;
    }

    private static ShadowMessage ack(long version, int code) {
        return new ShadowMessage(ShadowMessage.Method.ACK, version, code, code == 0 ? null : "too high", null);
    }

    @Test
    void ackRunsInTrustedTenantContext() {
        when(store.find(11L)).thenReturn(Optional.of(shadow(3, 0)));
        AtomicReference<Long> tenant = new AtomicReference<>();
        when(store.applyAck(anyLong(), anyLong(), anyLong(), any())).thenAnswer(inv -> {
            tenant.set(TenantContext.get());
            return true;
        });

        handler.handle(7L, "pk1", "dk1", ack(3, 0));

        verify(store).applyAck(7L, 11L, 3L, NOW);
        assertThat(tenant.get()).isEqualTo(7L);
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void rejectIsRecordedWithMessageAndProperty() {
        when(store.find(11L)).thenReturn(Optional.of(shadow(3, 0)));
        handler.handle(7L, "pk1", "dk1",
                new ShadowMessage(ShadowMessage.Method.ACK, 2, 5, "超出能力", "powerLimit"));
        verify(store).applyReject(7L, 11L, 2L, 5, "超出能力", "powerLimit", NOW);
        verify(store, never()).applyAck(anyLong(), anyLong(), anyLong(), any());
    }

    @Test
    void ackAboveCurrentVersionIsInvalid() {
        when(store.find(11L)).thenReturn(Optional.of(shadow(3, 0)));
        assertThatThrownBy(() -> handler.handle(7L, "pk1", "dk1", ack(4, 0)))
                .isInstanceOf(DecodeException.class)
                .extracting(e -> ((DecodeException) e).reason()).isEqualTo(DeadReason.INVALID_SHADOW);
        verify(store, never()).applyAck(anyLong(), anyLong(), anyLong(), any());
    }

    @Test
    void ackWithoutShadowRowIsInvalidUnlessVersionZero() {
        when(store.find(11L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> handler.handle(7L, "pk1", "dk1", ack(1, 0)))
                .isInstanceOf(DecodeException.class);
        assertThatCode(() -> handler.handle(7L, "pk1", "dk1", ack(0, 0))).doesNotThrowAnyException();
    }

    @Test
    void unknownDeviceIsDeadLettered() {
        when(devices.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> handler.handle(7L, "pk1", "dk1", ack(1, 0)))
                .isInstanceOf(DecodeException.class)
                .extracting(e -> ((DecodeException) e).reason()).isEqualTo(DeadReason.UNKNOWN_DEVICE);
    }

    @Test
    void getForcePublishesCurrentDocumentEvenWhenAcked() throws Exception {
        when(store.find(11L)).thenReturn(Optional.of(shadow(3, 3)));
        when(store.markSent(anyLong(), anyLong(), any(), any())).thenReturn(true);

        assertThat(handler.handle(7L, "pk1", "dk1", new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null)))
                .isTrue();

        ArgumentCaptor<DownlinkCommand> c = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(c.capture());
        JsonNode doc = JSON.readTree(c.getValue().payload());
        assertThat(doc.get("version").asLong()).isEqualTo(3);
        assertThat(doc.get("desired")).isEqualTo(JSON.readTree("{\"powerLimit\":60}"));
        assertThat(c.getValue().productKey()).isEqualTo("pk1");
        verify(store).markSent(11L, 3L, NOW, NOW.minusSeconds(5).plusMillis(1));
    }

    @Test
    void getIsThrottledWhenSameVersionWasJustSent() {
        // 认领失败 = 同一版本 get-min-interval 内已下发：不再写下行流，正常返回（流水线照常 ACK）
        when(store.find(11L)).thenReturn(Optional.of(shadow(3, 3)));
        when(store.markSent(anyLong(), anyLong(), any(), any())).thenReturn(false);

        assertThat(handler.handle(7L, "pk1", "dk1",
                new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null))).isFalse();

        verify(downlink, never()).publish(any());
    }

    @Test
    void getWithoutShadowSendsNothingWhenProductHasNoWritableProperty() {
        when(store.find(11L)).thenReturn(Optional.empty());
        when(thingModels.find("pk2")).thenReturn(Optional.of(new ProductProfile("standard-json",
                Map.of("temp", new PropertySpec("temp", "temp", DataType.DOUBLE, null, null, null, null, Map.of(),
                        false)))));

        handler.handle(7L, "pk2", "dk1", new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null));

        verify(downlink, never()).publish(any());
        verify(store, never()).markSent(anyLong(), anyLong(), any(), any());
    }

    @Test
    void getWithoutShadowPublishesVersionZero() throws Exception {
        when(store.find(11L)).thenReturn(Optional.empty());

        handler.handle(7L, "pk1", "dk1", new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null));

        ArgumentCaptor<DownlinkCommand> c = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(c.capture());
        JsonNode doc = JSON.readTree(c.getValue().payload());
        assertThat(doc.get("version").asLong()).isZero();
        assertThat(doc.get("desired").isEmpty()).isTrue();
        verify(store, never()).markSent(anyLong(), anyLong(), any(), any());
    }

    @Test
    void getDownlinkFailurePropagatesForRedelivery() {
        when(store.find(11L)).thenReturn(Optional.of(shadow(3, 0)));
        when(store.markSent(anyLong(), anyLong(), any(), any())).thenReturn(true);
        doThrow(new RedisConnectionFailureException("down")).when(downlink).publish(any());
        assertThatThrownBy(() -> handler.handle(7L, "pk1", "dk1",
                new ShadowMessage(ShadowMessage.Method.GET, 0, 0, null, null)))
                .isInstanceOf(RedisConnectionFailureException.class);
    }

    @Test
    void onConnectedPublishesUnackedInTenantContext() {
        when(store.findUnacked(anyCollection())).thenReturn(List.of(new DeviceShadowMapper.UnackedDevice("dk1", 11L)));
        when(store.find(11L)).thenReturn(Optional.of(shadow(3, 1)));
        AtomicReference<Long> tenant = new AtomicReference<>();
        when(store.markSent(anyLong(), anyLong(), any(), any())).thenAnswer(inv -> {
            tenant.set(TenantContext.get());
            return true;
        });

        handler.onConnected(7L, "pk1", "dk1");

        verify(downlink).publish(any());
        assertThat(tenant.get()).isEqualTo(7L);
    }

    @Test
    void onConnectedDoesNotPublishWhenClaimFails() {
        when(store.findUnacked(anyCollection())).thenReturn(List.of(new DeviceShadowMapper.UnackedDevice("dk1", 11L)));
        DeviceShadow s = shadow(3, 1);
        s.setLastSentVersion(3L);
        s.setSendAttempts(1);
        s.setLastSentAt(OffsetDateTime.ofInstant(NOW.minusSeconds(5), ZoneOffset.UTC));
        when(store.find(11L)).thenReturn(Optional.of(s));
        when(store.markSent(anyLong(), anyLong(), any(), any())).thenReturn(false);

        handler.onConnected(7L, "pk1", "dk1");

        verify(downlink, never()).publish(any());
    }

    @Test
    void onConnectedNeverThrows() {
        when(store.findUnacked(anyCollection())).thenThrow(new IllegalStateException("db down"));
        assertThatCode(() -> handler.onConnected(7L, "pk1", "dk1")).doesNotThrowAnyException();

        org.mockito.Mockito.doReturn(List.of(new DeviceShadowMapper.UnackedDevice("dk1", 11L)))
                .when(store).findUnacked(anyCollection());
        when(store.find(11L)).thenReturn(Optional.of(shadow(3, 1)));
        when(store.markSent(anyLong(), anyLong(), any(), any())).thenReturn(true);
        doThrow(new RedisConnectionFailureException("down")).when(downlink).publish(any());
        assertThatCode(() -> handler.onConnected(7L, "pk1", "dk1")).doesNotThrowAnyException();
        assertThat(TenantContext.get()).isNull();
    }

    @Test
    void onConnectedFailureOfOneDeviceDoesNotStopOthers() {
        when(store.findUnacked(anyCollection())).thenReturn(List.of(
                new DeviceShadowMapper.UnackedDevice("dk1", 11L),
                new DeviceShadowMapper.UnackedDevice("dk2", 12L)));
        when(store.find(11L)).thenThrow(new IllegalStateException("boom"));
        DeviceShadow other = shadow(2, 0);
        other.setDeviceId(12L);
        when(store.find(12L)).thenReturn(Optional.of(other));
        when(store.markSent(anyLong(), anyLong(), any(), any())).thenReturn(true);
        Map<String, String> batch = new LinkedHashMap<>();
        batch.put("dk1", "pk1");
        batch.put("dk2", "pk1");

        handler.onConnected(7L, batch);

        ArgumentCaptor<DownlinkCommand> c = ArgumentCaptor.forClass(DownlinkCommand.class);
        verify(downlink).publish(c.capture());
        assertThat(c.getValue().deviceKey()).isEqualTo("dk2");
    }
}
