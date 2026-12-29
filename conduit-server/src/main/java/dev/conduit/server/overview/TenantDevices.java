package dev.conduit.server.overview;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.tenant.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** 一个租户全部设备的精简信息、在线状态与最后上报时间，按调用者的可见范围过滤。设备很多时取自共用快照（{@link Snapshots}），否则实时读取。 */
@Component
public class TenantDevices {

    private static final Logger log = LoggerFactory.getLogger(TenantDevices.class);

    /** 可见设备不超过这么多时每次实时读，超过才用共用快照。 */
    public static final int REAL_TIME_LIMIT = 1_000;

    private final DeviceMapper devices;
    private final PresenceStore presence;
    private final LatestValueStore latest;
    private final Snapshots snapshots;

    public TenantDevices(DeviceMapper devices, PresenceStore presence, LatestValueStore latest, Snapshots snapshots) {
        this.devices = devices;
        this.presence = presence;
        this.latest = latest;
        this.snapshots = snapshots;
    }

    /**
     * @param devices     设备（id、产品、站点、Key、名称、状态）
     * @param states      在线状态，键为设备 Key；读不到时为 null
     * @param reportedAt  最后上报时间（毫秒），从未上报的没有；读不到时为 null
     */
    public record View(List<Device> devices, Map<String, Presence> states, Map<String, Long> reportedAt) {

        /** 设备是否在线；在线状态读不到时按不在线，调用方须先看 {@link #states} 是否为 null。 */
        public boolean online(Device d) {
            Presence p = states == null ? null : states.get(d.getDeviceKey());
            return p != null && p.online();
        }
    }

    /** 提前在后台读取一个租户的设备与状态。 */
    void warm(long tenant) {
        if (TenantContext.callAs(tenant, () -> devices.selectCount(null)) > REAL_TIME_LIMIT) {
            snapshots.warm(key(tenant), loader(tenant));
        }
    }

    /**
     * 一批设备的在线状态：不多时现读，很多时取共用快照（最多晚约一分钟）。快照含整个租户，
     * 调用方只能按自己已查出的设备取用。
     *
     * @param deviceKeys 当前租户中已按可见范围查出的设备
     * @return 键为设备 Key；Redis 不可用时为 null
     */
    public Map<String, Presence> states(List<String> deviceKeys) {
        if (deviceKeys.size() > REAL_TIME_LIMIT) {
            long tenant = TenantContext.require();
            return snapshots.get(key(tenant), loader(tenant)).states();
        }
        try {
            return presence.getAll(deviceKeys);
        } catch (DataAccessException e) {
            log.warn("Presence store unavailable, online counts omitted: {}", e.toString());
            return null;
        }
    }

    private static String key(long tenant) {
        return "devices:" + tenant;
    }

    private Supplier<View> loader(long tenant) {
        return () -> TenantContext.callAs(tenant, this::load);
    }

    /** 当前租户中调用者可见的设备。 */
    public View visible() {
        if (devices.selectCount(null) <= REAL_TIME_LIMIT) {
            // 设备不多时现查只要几毫秒，刚建的设备立即算进去；数据库已按可见范围过滤
            return load();
        }
        long tenant = TenantContext.require();
        View all = snapshots.get(key(tenant), loader(tenant));
        AuthorizationContext.State auth = AuthorizationContext.current();
        if (auth == null || auth.scope().tenantPermission("device.read")) {
            return all;
        }
        // 只授权了部分项目或站点：可见范围每次都查数据库，撤权立即生效
        Set<Long> ids = new HashSet<>();
        devices.selectList(new LambdaQueryWrapper<Device>().select(Device::getId)).forEach(d -> ids.add(d.getId()));
        return new View(all.devices().stream().filter(d -> ids.contains(d.getId())).toList(), all.states(), all.reportedAt());
    }

    private View load() {
        List<Device> list = devices.selectList(new LambdaQueryWrapper<Device>().select(Device::getId, Device::getProductId,
                Device::getSiteId, Device::getDeviceKey, Device::getName, Device::getStatus));
        List<String> keys = list.stream().map(Device::getDeviceKey).toList();
        try {
            return new View(list, presence.getAll(keys), latest.lastReportTimes(keys));
        } catch (DataAccessException e) {
            log.warn("Redis unavailable, presence omitted from the home page: {}", e.toString());
            return new View(list, null, null);
        }
    }
}
