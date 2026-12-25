package dev.conduit.server.alarm;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 设备映射缓存与告警配置的单元测试（不依赖数据库）：命中、失效、不存在不缓存、坏时区回落、非正配置拒绝。 */
class DeviceScopeCacheTest {

    @Test
    void hitsInvalidatesAndFallsBackOnBadZone() {
        DeviceScopeMapper mapper = mock(DeviceScopeMapper.class);
        when(mapper.find("dk")).thenReturn(new DeviceScopeMapper.Row(1, 2, 3, "Not/AZone", "DISABLED", "ACTIVE", null));
        DeviceScopeCache cache = new DeviceScopeCache(mapper, AlarmProperties.defaults());

        DeviceScope s = cache.of(7, "dk");
        assertThat(s).isEqualTo(new DeviceScope(1, 2, 3, ZoneId.of("Asia/Shanghai"), "DISABLED", "ACTIVE"));
        assertThat(s.active()).isFalse();
        assertThat(new DeviceScope(1, 2, 3, ZoneId.of("Asia/Shanghai")).active()).isTrue();
        assertThat(new DeviceScope(1, 2, 3, ZoneId.of("Asia/Shanghai"), "ENABLED", "DISABLED").active()).isFalse();
        cache.of(7, "dk");
        verify(mapper, times(1)).find("dk");
        cache.invalidate("dk");
        cache.of(7, "dk");
        verify(mapper, times(2)).find("dk");
    }

    @Test
    void expiryIsJitteredAroundTtl() {
        Duration ttl = Duration.ofMinutes(5);
        assertThat(DeviceScopeCache.jittered(ttl, 0.0)).isEqualTo(Duration.ofMinutes(4));
        assertThat(DeviceScopeCache.jittered(ttl, 0.5)).isEqualTo(ttl);
        assertThat(DeviceScopeCache.jittered(ttl, 1.0)).isEqualTo(Duration.ofMinutes(6));
        for (int i = 0; i < 100; i++) {
            long nanos = DeviceScopeCache.jittered(ttl).toNanos();
            assertThat(nanos).isBetween(Duration.ofMinutes(4).toNanos(), Duration.ofMinutes(6).toNanos());
        }
    }

    @Test
    void missingDeviceReturnsNullAndIsNotCached() {
        DeviceScopeMapper mapper = mock(DeviceScopeMapper.class);
        when(mapper.find(anyString())).thenReturn(null);
        DeviceScopeCache cache = new DeviceScopeCache(mapper, AlarmProperties.defaults());
        assertThat(cache.of(7, "gone")).isNull();
        assertThat(cache.of(7, "gone")).isNull();
        verify(mapper, times(2)).find("gone");
    }

    @Test
    void nonPositivePropertiesRejected() {
        assertThatThrownBy(() -> new AlarmProperties(Duration.ZERO, Duration.ofMinutes(5), Duration.ofSeconds(2),
                Duration.ofMinutes(10), Duration.ofSeconds(60), Duration.ofDays(90)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(AlarmProperties.defaults().rulePoll()).isEqualTo(Duration.ofSeconds(5));
    }
}
