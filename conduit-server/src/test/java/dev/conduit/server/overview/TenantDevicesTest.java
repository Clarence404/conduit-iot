package dev.conduit.server.overview;

import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.authorization.AuthorizedScope;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 设备不多时每次实时读；很多时共用一份，并按可见范围过滤。 */
class TenantDevicesTest {

    private final DeviceMapper mapper = mock(DeviceMapper.class);
    private final Snapshots snapshots = new Snapshots(Clock.systemUTC());
    private final TenantDevices devices = new TenantDevices(mapper, mock(PresenceStore.class), mock(LatestValueStore.class), snapshots);

    @AfterEach
    void close() {
        AuthorizationContext.clear();
        snapshots.destroy();
    }

    private static List<Device> list(long... ids) {
        return LongStream.of(ids).mapToObj(i -> {
            Device d = new Device();
            d.setId(i);
            d.setDeviceKey("dk" + i);
            return d;
        }).toList();
    }

    private List<Long> visible() {
        return TenantContext.callAs(7L, devices::visible).devices().stream().map(Device::getId).toList();
    }

    @Test
    void smallTenantsAreAlwaysReadLive() {
        when(mapper.selectCount(any())).thenReturn(1_000L);
        when(mapper.selectList(any())).thenReturn(list(1), list(1, 2));

        assertThat(visible()).containsExactly(1L);
        assertThat(visible()).containsExactly(1L, 2L);
    }

    @Test
    void largeTenantsShareOneReadAndWarmUpFillsIt() {
        when(mapper.selectCount(any())).thenReturn(1_001L);
        when(mapper.selectList(any())).thenReturn(list(1, 2, 3));

        devices.warm(7L);
        assertThat(visible()).containsExactly(1L, 2L, 3L);
        assertThat(visible()).containsExactly(1L, 2L, 3L);
        verify(mapper, times(1)).selectList(any());
    }

    @Test
    void scopedUsersSeeOnlyTheirDevicesFromTheSharedRead() {
        when(mapper.selectCount(any())).thenReturn(5_000L);
        when(mapper.selectList(any())).thenReturn(list(1, 2, 3), list(2));
        assertThat(visible()).hasSize(3);

        AuthorizationContext.set(new AuthorizedScope(7L, List.of(), true), "device.read");
        assertThat(visible()).containsExactly(2L);
    }
}
