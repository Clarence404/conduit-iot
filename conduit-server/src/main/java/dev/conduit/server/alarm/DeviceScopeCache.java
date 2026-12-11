package dev.conduit.server.alarm;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import dev.conduit.server.tenant.TenantContext;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.ZoneId;

/**
 * 设备到「项目、站点、时区」的映射缓存（V0.5-B spec 6.2），供规则运行时的 {@code instanceKeys} 与按日累计使用。
 * 变更时按设备失效（{@link #invalidate}），否则 {@code conduit.alarm.device-cache-ttl}（默认 5 分钟）后过期；
 * 站点本身的时区或所属项目变更只靠过期生效。
 * <p><b>数据库错误不吞</b>：{@link #of} 在读库失败时原样抛出，调用方（运行时处理器）据此让该流从存档重放；
 * 只有设备确实不存在才返回 null（不缓存）。
 */
@Component
public class DeviceScopeCache {

    /** 缓存条目上限，防止设备数极大时占用过多内存。 */
    static final long MAX_SIZE = 500_000;
    /** 站点时区缺省值（V6 的列缺省值）。 */
    static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Shanghai");

    private final DeviceScopeMapper mapper;
    private final Cache<String, Entry> cache;

    public DeviceScopeCache(DeviceScopeMapper mapper, AlarmProperties props) {
        this.mapper = mapper;
        this.cache = Caffeine.newBuilder().expireAfterWrite(props.deviceCacheTtl()).maximumSize(MAX_SIZE).build();
    }

    /** 缓存条目：带租户 id，防止同名 deviceKey 被另一租户误用（deviceKey 全平台唯一，仅作保险）。 */
    private record Entry(long tenantId, DeviceScope scope) {
    }

    /**
     * 取设备的范围映射。
     *
     * @return 设备所在的项目、站点与时区；设备不存在（含不属于该租户）返回 null
     * @throws RuntimeException 读库失败时原样抛出（不返回 null、不缓存）
     */
    public DeviceScope of(long tenantId, String deviceKey) {
        Entry hit = cache.getIfPresent(deviceKey);
        if (hit != null && hit.tenantId() == tenantId) {
            return hit.scope();
        }
        DeviceScopeMapper.Row row = TenantContext.callAs(tenantId, () -> mapper.find(deviceKey));
        if (row == null) {
            return null;
        }
        DeviceScope scope = new DeviceScope(row.deviceId(), row.projectId(), row.siteId(), zone(row.timezone()));
        cache.put(deviceKey, new Entry(tenantId, scope));
        return scope;
    }

    /** 使该设备的映射失效；设备改站点 / 资产、被删除后调用。 */
    public void invalidate(String deviceKey) {
        cache.invalidate(deviceKey);
    }

    /** 解析时区；空或无法识别时取缺省值，不让一个坏时区拖垮整台设备的规则。 */
    static ZoneId zone(String id) {
        if (id == null || id.isBlank()) {
            return DEFAULT_ZONE;
        }
        try {
            return ZoneId.of(id);
        } catch (DateTimeException e) {
            return DEFAULT_ZONE;
        }
    }
}
