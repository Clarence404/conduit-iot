package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import dev.conduit.server.device.DeviceMapper.ProductStatusCount;
import dev.conduit.server.device.DeviceStats.ProductCounts;
import dev.conduit.server.device.DeviceStats.Snapshot;
import dev.conduit.server.overview.Snapshots;
import dev.conduit.server.overview.TenantDevices;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.tenant.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.data.redis.RedisConnectionFailureException;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DeviceStats 单元测试：按产品统计设备数、启用数与在线数；Redis 不可用时在线数为 null；空产品集合不读 Redis。 */
class DeviceStatsTest {

    private final DeviceMapper devices = mock(DeviceMapper.class);
    private final PresenceStore presence = mock(PresenceStore.class);
    private final Snapshots snapshots = new Snapshots(Clock.systemUTC());
    private final DeviceStats stats = new DeviceStats(devices,
            new TenantDevices(devices, presence, mock(LatestValueStore.class), snapshots));

    @AfterEach
    void close() {
        snapshots.destroy();
    }

    private static Device device(long productId, String deviceKey) {
        Device d = new Device();
        d.setProductId(productId);
        d.setDeviceKey(deviceKey);
        d.setName("设备 " + deviceKey);
        d.setStatus(Device.ENABLED);
        return d;
    }

    private void givenTwoProducts() {
        when(devices.countByProductAndStatus(isNull())).thenReturn(List.of(
                new ProductStatusCount(1, "ENABLED", 2),
                new ProductStatusCount(1, "DISABLED", 1),
                new ProductStatusCount(2, "ENABLED", 1)));
        when(devices.selectBrief(isNull())).thenReturn(List.of(
                device(1, "a"), device(1, "b"), device(1, "c"), device(2, "d")));
    }

    /** 一个站点 5 万台时照常统计（曾因上限 2 万台被拒绝，资产页显示加载失败）。 */
    @Test
    void scopeWithFiftyThousandDevicesIsCounted() {
        List<Device> many = IntStream.range(0, 50_001).mapToObj(i -> device(1, "k" + i)).toList();
        when(devices.selectCount(any())).thenReturn(50_001L);
        when(devices.selectList(ArgumentMatchers.<Wrapper<Device>>any())).thenReturn(many);
        when(presence.getAll(anyList())).thenReturn(Map.of("k7", new Presence(true, 1, "")));

        for (int i = 0; i < 3; i++) {
            assertThat(TenantContext.callAs(7L, () -> stats.scope(null)))
                    .isEqualTo(new DeviceStats.DeviceStatsView(50_001, 50_001, 0, 0, 1, 50_000));
        }
        // 产品列表、设备统计共用一次读取
        when(devices.selectBrief(isNull())).thenReturn(many);
        assertThat(TenantContext.callAs(7L, () -> stats.snapshot(null)).onlineCount()).isEqualTo(1);
        verify(presence, times(1)).getAll(anyList());
    }

    @Test
    void countsDevicesEnabledAndOnlinePerProduct() {
        givenTwoProducts();
        when(presence.getAll(List.of("a", "b", "c", "d"))).thenReturn(Map.of(
                "a", new Presence(true, 1, ""),
                "b", new Presence(false, 1, ""),
                "d", new Presence(true, 1, "")));

        Snapshot s = stats.snapshot(null);

        assertThat(s.of(1)).isEqualTo(new ProductCounts(3, 2, 1));
        assertThat(s.of(2)).isEqualTo(new ProductCounts(1, 1, 1));
        assertThat(s.of(99)).isEqualTo(new ProductCounts(0, 0, 0));
        assertThat(s.deviceCount()).isEqualTo(4);
        assertThat(s.enabledCount()).isEqualTo(3);
        assertThat(s.onlineCount()).isEqualTo(2);
        assertThat(s.presenceAvailable()).isTrue();
        assertThat(s.devices()).hasSize(4);
    }

    @Test
    void redisUnavailableLeavesOnlineCountsNullButKeepsDeviceCounts() {
        givenTwoProducts();
        when(presence.getAll(anyList())).thenThrow(new RedisConnectionFailureException("down"));

        Snapshot s = stats.snapshot(null);

        assertThat(s.presenceAvailable()).isFalse();
        assertThat(s.of(1)).isEqualTo(new ProductCounts(3, 2, null));
        assertThat(s.of(99)).isEqualTo(new ProductCounts(0, 0, null));
        assertThat(s.onlineCount()).isNull();
        assertThat(s.deviceCount()).isEqualTo(4);
    }

    @Test
    void productsWithoutDevicesDoNotTouchRedis() {
        when(devices.countByProductAndStatus(List.of(7L))).thenReturn(List.of());
        when(devices.selectBrief(List.of(7L))).thenReturn(List.of());

        Snapshot s = stats.snapshot(List.of(7L));

        assertThat(s.of(7)).isEqualTo(new ProductCounts(0, 0, 0));
        assertThat(s.onlineCount()).isZero();
        verify(presence, never()).getAll(anyList());
    }
}
