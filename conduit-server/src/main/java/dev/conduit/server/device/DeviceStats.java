package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.device.DeviceMapper.ProductStatusCount;
import dev.conduit.server.organization.OrganizationScope;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按产品统计设备数、启用数与在线数：设备数与启用数来自 PostgreSQL 分组计数（租户拦截器过滤），
 * 在线数来自 Redis 在线状态（一次管道批量读取）。Redis 不可用时在线数为 null，其余照常。
 * 供产品列表/详情的「设备（在线/总数）」与首页总览使用。本期把统计范围内的设备全部读出，设备到万级时改为增量计数（见 backlog）。
 * <p>V0.6-A 另有按组织范围的统计 {@link #scope}（{@code GET /api/v1/device-stats}），范围内设备数超过
 * {@code conduit.device-stats.max-devices}（缺省 2 万，只供测试调小）时拒绝。
 */
@Component
public class DeviceStats {

    private static final Logger log = LoggerFactory.getLogger(DeviceStats.class);

    /** 范围设备统计的设备数上限缺省值。 */
    static final int DEFAULT_MAX_DEVICES = 20_000;

    private final DeviceMapper devices;
    private final PresenceStore presence;
    private final int maxDevices;

    /** 单元测试用：范围统计上限取缺省值。 */
    public DeviceStats(DeviceMapper devices, PresenceStore presence) {
        this(devices, presence, DEFAULT_MAX_DEVICES);
    }

    @Autowired
    public DeviceStats(DeviceMapper devices, PresenceStore presence,
                       @Value("${conduit.device-stats.max-devices:20000}") int maxDevices) {
        if (maxDevices <= 0) {
            throw new IllegalArgumentException("conduit.device-stats.max-devices 必须为正数");
        }
        this.devices = devices;
        this.presence = presence;
        this.maxDevices = maxDevices;
    }

    /**
     * 范围设备统计（V0.6-A spec 4.2）。
     *
     * @param total    范围内设备总数
     * @param enabled  启用数
     * @param disabled 停用数
     * @param retired  退役数
     * @param online   在线数，只算启用设备；Redis 不可用时为 null
     * @param offline  离线数 = 启用 − 在线；Redis 不可用时为 null
     */
    public record DeviceStatsView(int total, int enabled, int disabled, int retired, Integer online, Integer offline) {
    }

    /**
     * 按组织范围统计调用者可见的设备（设备由租户与范围拦截器按当前请求的权限码过滤，组织范围再收窄到项目 / 站点 / 资产）。
     * 先 {@code selectCount} 判上限，再只取 {@code (device_key, status)}；在线数只读启用设备的 Redis 在线状态（一次 pipeline）。
     *
     * @param scope 由 {@code OrganizationScopeResolver} 解析的范围；null 表示调用者可见的全租户
     * @throws ApiException 400 {@code SCOPE_TOO_LARGE}：范围内设备数超过上限
     */
    public DeviceStatsView scope(OrganizationScope scope) {
        LambdaQueryWrapper<Device> count = new LambdaQueryWrapper<>();
        if (scope != null) {
            scope.applyTo(count);
        }
        long n = devices.selectCount(count);
        if (n > maxDevices) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "范围内设备超过 " + maxDevices + " 台，请缩小范围",
                    "SCOPE_TOO_LARGE").with("maxDevices", maxDevices);
        }
        LambdaQueryWrapper<Device> q = new LambdaQueryWrapper<Device>().select(Device::getDeviceKey, Device::getStatus);
        if (scope != null) {
            scope.applyTo(q);
        }
        int enabled = 0;
        int disabled = 0;
        int retired = 0;
        List<Device> rows = devices.selectList(q);
        List<String> enabledKeys = new ArrayList<>();
        for (Device d : rows) {
            switch (d.getStatus()) {
                case Device.ENABLED -> {
                    enabled++;
                    enabledKeys.add(d.getDeviceKey());
                }
                case Device.RETIRED -> retired++;
                default -> disabled++;
            }
        }
        Integer online = countOnline(enabledKeys);
        return new DeviceStatsView(rows.size(), enabled, disabled, retired, online,
                online == null ? null : enabled - online);
    }

    /** 启用设备中在线的台数；没有启用设备时为 0（不访问 Redis）；Redis 不可用时记告警并返回 null。 */
    private Integer countOnline(List<String> enabledKeys) {
        if (enabledKeys.isEmpty()) {
            return 0;
        }
        try {
            return (int) presence.getAll(enabledKeys).values().stream().filter(Presence::online).count();
        } catch (DataAccessException e) {
            log.warn("Presence store unavailable, scoped online counts omitted: {}", e.toString());
            return null;
        }
    }

    /**
     * 一个产品的设备计数。
     *
     * @param deviceCount  设备总数
     * @param enabledCount 启用的设备数
     * @param onlineCount  在线设备数；Redis 不可用时为 null
     */
    public record ProductCounts(int deviceCount, int enabledCount, Integer onlineCount) {

        /** 没有设备的产品：在线数随 Redis 是否可用为 0 或 null。 */
        static ProductCounts empty(boolean presenceAvailable) {
            return new ProductCounts(0, 0, presenceAvailable ? 0 : null);
        }
    }

    /**
     * 一次统计的结果。
     *
     * @param devices    统计范围内的设备精简信息（id、productId、deviceKey、name、status）
     * @param byProduct  有设备的产品的计数，键为产品 id
     * @param onlineKeys 在线设备的 deviceKey；Redis 不可用时为 null
     */
    public record Snapshot(List<Device> devices, Map<Long, ProductCounts> byProduct, Set<String> onlineKeys) {

        /** 是否成功读到了在线状态。 */
        public boolean presenceAvailable() {
            return onlineKeys != null;
        }

        /** 指定产品的计数；该产品没有设备时为 0（在线数在 Redis 不可用时为 null）。 */
        public ProductCounts of(long productId) {
            return byProduct.getOrDefault(productId, ProductCounts.empty(presenceAvailable()));
        }

        /** 统计范围内的设备总数。 */
        public int deviceCount() {
            return byProduct.values().stream().mapToInt(ProductCounts::deviceCount).sum();
        }

        /** 统计范围内启用的设备数。 */
        public int enabledCount() {
            return byProduct.values().stream().mapToInt(ProductCounts::enabledCount).sum();
        }

        /** 统计范围内的在线设备数；Redis 不可用时为 null。 */
        public Integer onlineCount() {
            return onlineKeys == null ? null : onlineKeys.size();
        }
    }

    /**
     * 统计设备：PostgreSQL 分组计数得到每个产品的设备数与启用数，再批量读 Redis 在线状态得到在线数。
     *
     * @param productIds 限定的产品 id；null 表示当前租户全部产品
     * @return 统计结果；Redis 不可用时 onlineKeys 为 null、各产品在线数为 null
     */
    public Snapshot snapshot(Collection<Long> productIds) {
        List<ProductStatusCount> counts = devices.countByProductAndStatus(productIds);
        List<Device> brief = devices.selectBrief(productIds);
        Set<String> online = onlineKeys(brief);

        Map<Long, Integer> onlineByProduct = new HashMap<>();
        if (online != null) {
            for (Device d : brief) {
                if (online.contains(d.getDeviceKey())) {
                    onlineByProduct.merge(d.getProductId(), 1, Integer::sum);
                }
            }
        }
        Map<Long, int[]> totals = new HashMap<>();
        for (ProductStatusCount c : counts) {
            int[] t = totals.computeIfAbsent(c.productId(), id -> new int[2]);
            t[0] += c.count();
            if (Device.ENABLED.equals(c.status())) {
                t[1] += c.count();
            }
        }
        Map<Long, ProductCounts> byProduct = new HashMap<>();
        totals.forEach((productId, t) -> byProduct.put(productId, new ProductCounts(t[0], t[1],
                online == null ? null : onlineByProduct.getOrDefault(productId, 0))));
        return new Snapshot(brief, byProduct, online);
    }

    /**
     * 读取在线设备集合。没有设备时直接返回空集合（不访问 Redis）；Redis 不可用时记录告警并返回 null。
     */
    private Set<String> onlineKeys(List<Device> brief) {
        if (brief.isEmpty()) {
            return Set.of();
        }
        try {
            Map<String, Presence> states = presence.getAll(brief.stream().map(Device::getDeviceKey).toList());
            Set<String> online = new HashSet<>();
            states.forEach((deviceKey, p) -> {
                if (p.online()) {
                    online.add(deviceKey);
                }
            });
            return online;
        } catch (DataAccessException e) {
            log.warn("Presence store unavailable, online counts omitted", e);
            return null;
        }
    }
}
