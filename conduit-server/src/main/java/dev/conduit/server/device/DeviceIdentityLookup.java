package dev.conduit.server.device;

import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.DeviceIdentityMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 设备身份查询：缓存优先，Redis 不可用时降级直查 PostgreSQL。 */
@Component
public class DeviceIdentityLookup {

    private static final Logger log = LoggerFactory.getLogger(DeviceIdentityLookup.class);

    /** 批量回源时单次 IN 查询的 deviceKey 个数上限。 */
    static final int DB_CHUNK = 1000;

    private final DeviceIdentityCache cache;
    private final DeviceIdentityMapper identities;

    public DeviceIdentityLookup(DeviceIdentityCache cache, DeviceIdentityMapper identities) {
        this.cache = cache;
        this.identities = identities;
    }

    /**
     * 按 deviceKey 查设备身份（跨租户）：先查缓存，未命中或 Redis 不可用时直查 PostgreSQL，再回填缓存。
     * 回填失败只记录告警，不影响结果。设备不存在返回 empty（不缓存空结果）。
     */
    public Optional<DeviceIdentity> findForMqtt(String deviceKey) {
        return findWithPurpose(deviceKey, "mqtt-auth");
    }

    /** 流水线按可信的全局 deviceKey 查询设备身份。 */
    public Optional<DeviceIdentity> find(String deviceKey) {
        return findWithPurpose(deviceKey, "pipeline-identity");
    }

    /**
     * 下行路由查网关身份（V0.4-D：取网关的 productKey 拼 {@code down/sub/*} topic）。缓存优先，未命中时以
     * {@code callAsSystem("downlink-route")} 回源（每次回源一行 INFO；缓存 5 分钟，通常每台网关每 5 分钟至多一次）。
     */
    public Optional<DeviceIdentity> findForDownlink(String deviceKey) {
        return findWithPurpose(deviceKey, "downlink-route");
    }

    /**
     * 批量查设备身份（流水线按批使用）：先一次 MGET 查缓存，未命中的一次进入系统模式、按每块 {@value #DB_CHUNK} 个
     * IN 查询回源 PostgreSQL，再一次 pipeline 回填缓存。Redis 不可用时（DataAccessException）全部回源且不回填，回填失败只记告警。
     * 返回 deviceKey 到身份的映射，查不到的设备不出现在结果中。数据库异常原样抛出（由调用方决定重试或逐条隔离）。
     */
    public Map<String, DeviceIdentity> findAll(Collection<String> deviceKeys) {
        Map<String, DeviceIdentity> result = new HashMap<>();
        if (deviceKeys.isEmpty()) {
            return result;
        }
        boolean cacheUp = true;
        try {
            result.putAll(cache.getAll(deviceKeys));
        } catch (DataAccessException e) {
            cacheUp = false;
            log.warn("Identity cache unavailable, falling back to database: {}", e.getMessage());
        }
        List<String> misses = new ArrayList<>();
        for (String deviceKey : new LinkedHashSet<>(deviceKeys)) {
            if (!result.containsKey(deviceKey)) {
                misses.add(deviceKey);
            }
        }
        if (misses.isEmpty()) {
            return result;
        }
        // 同一批设备的缓存往往同时过期（同时建连、同时回填），一批可能上千台未命中：
        // 一次进入系统模式、按块 IN 查询，再一次 pipeline 回填。逐台查询时，8,000 台同时过期的那一批
        // 身份阶段长达 11～19 秒并刷出 8,000 行 INFO（2026-12-02 压测）
        List<DeviceIdentity> loaded = TenantContext.callAsSystem("pipeline-identity", () -> {
            List<DeviceIdentity> rows = new ArrayList<>(misses.size());
            for (int from = 0; from < misses.size(); from += DB_CHUNK) {
                rows.addAll(identities.findIdentities(misses.subList(from, Math.min(from + DB_CHUNK, misses.size()))));
            }
            return rows;
        });
        for (DeviceIdentity identity : loaded) {
            result.put(identity.deviceKey(), identity);
        }
        if (cacheUp && !loaded.isEmpty()) {
            try {
                cache.putAll(loaded);
            } catch (DataAccessException e) {
                log.warn("Failed to fill identity cache: {}", e.getMessage());
            }
        }
        return result;
    }

    /** 缓存未命中时经系统模式访问唯一的跨租户身份 Mapper。 */
    private Optional<DeviceIdentity> findWithPurpose(String deviceKey, String purpose) {
        try {
            Optional<DeviceIdentity> cached = cache.get(deviceKey);
            if (cached.isPresent()) {
                return cached;
            }
        } catch (DataAccessException e) {
            log.warn("Identity cache unavailable, falling back to database: {}", e.getMessage());
        }

        DeviceIdentity identity = loadFromDatabase(deviceKey, purpose);
        if (identity == null) {
            return Optional.empty();
        }
        fillCache(identity);
        return Optional.of(identity);
    }

    /** 经系统模式直查 PostgreSQL，设备不存在返回 null。 */
    private DeviceIdentity loadFromDatabase(String deviceKey, String purpose) {
        return TenantContext.callAsSystem(purpose, () -> identities.findIdentity(deviceKey));
    }

    /** 回填缓存；失败只记告警并返回 false（批量场景据此不再对不可用的 Redis 逐条重试）。 */
    private boolean fillCache(DeviceIdentity identity) {
        try {
            cache.put(identity);
            return true;
        } catch (DataAccessException e) {
            log.warn("Failed to fill identity cache: {}", e.getMessage());
            return false;
        }
    }
}
