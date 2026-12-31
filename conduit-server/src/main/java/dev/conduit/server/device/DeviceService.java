package dev.conduit.server.device;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.device.DeviceDtos.CreateDeviceRequest;
import dev.conduit.server.device.DeviceDtos.AssignDeviceRequest;
import dev.conduit.server.device.DeviceDtos.DeviceAssignmentView;
import dev.conduit.server.device.DeviceDtos.DeviceCreated;
import dev.conduit.server.device.DeviceDtos.DeviceView;
import dev.conduit.server.device.DeviceDtos.SecretView;
import dev.conduit.server.device.DeviceDtos.UpdateDeviceRequest;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.credential.ActiveRotations;
import dev.conduit.server.credential.CredentialRotation;
import dev.conduit.server.credential.CredentialDtos.ActiveRotationView;
import dev.conduit.server.device.gateway.SubDeviceUnboundEvent;
import dev.conduit.server.ota.ActiveUpgrades;
import dev.conduit.server.ota.OtaDtos.ActiveUpgradeView;
import dev.conduit.server.ota.OtaUpgrade;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.organization.Asset;
import dev.conduit.server.organization.AssetMapper;
import dev.conduit.server.organization.OrganizationScope;
import dev.conduit.server.organization.OrganizationService;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.AccessProtocol;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.product.ProductService;
import dev.conduit.server.security.KeyGenerator;
import dev.conduit.server.security.SecretHasher;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 设备管理：创建、查询、修改、重置密钥、删除。设备属于当前租户（租户过滤由拦截器完成）；
 * 在线状态来自 Redis Presence，最近上报时间来自最新值存储。涉及接入鉴权的变更要同步清除身份缓存。
 */
@Service
public class DeviceService {

    private static final Logger log = LoggerFactory.getLogger(DeviceService.class);

    private final DeviceMapper devices;
    private final ProductMapper products;
    private final ProductService productService;
    private final KeyGenerator keys;
    private final SecretHasher hasher;
    private final DeviceIdentityCache identityCache;
    private final LatestValueStore latest;
    private final PresenceStore presence;
    private final Clock clock;
    private final SiteMapper sites;
    private final OrganizationService organizations;
    private final DeviceKeyPolicy keyPolicy;
    private final DeviceKeyTombstoneMapper tombstones;
    private final ActiveRotations activeRotations;
    private final ActiveUpgrades activeUpgrades;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final DeviceScopeCache scopeCache;
    private final AssetMapper assets;
    private final DeviceDisconnector disconnector;

    public DeviceService(DeviceMapper devices, ProductMapper products, ProductService productService,
                         KeyGenerator keys, SecretHasher hasher, DeviceIdentityCache identityCache,
                         LatestValueStore latest, PresenceStore presence, Clock clock,
                         SiteMapper sites, OrganizationService organizations, DeviceKeyPolicy keyPolicy,
                         DeviceKeyTombstoneMapper tombstones, ActiveRotations activeRotations,
                         ActiveUpgrades activeUpgrades, ApplicationEventPublisher events,
                         TransactionTemplate tx, DeviceScopeCache scopeCache, AssetMapper assets,
                         DeviceDisconnector disconnector) {
        this.devices = devices;
        this.products = products;
        this.productService = productService;
        this.keys = keys;
        this.hasher = hasher;
        this.identityCache = identityCache;
        this.latest = latest;
        this.presence = presence;
        this.clock = clock;
        this.sites = sites;
        this.organizations = organizations;
        this.keyPolicy = keyPolicy;
        this.tombstones = tombstones;
        this.activeRotations = activeRotations;
        this.activeUpgrades = activeUpgrades;
        this.events = events;
        this.tx = tx;
        this.scopeCache = scopeCache;
        this.assets = assets;
        this.disconnector = disconnector;
    }

    /**
     * 创建设备：校验产品存在（不存在抛 404），生成 deviceKey 与明文密钥，库中只存加盐哈希。明文密钥只在返回值中出现这一次。
     */
    public DeviceCreated create(CreateDeviceRequest request) {
        Product product = productService.require(request.productKey());
        String secret = keys.deviceSecret();
        String salt = hasher.newSalt();

        Device d = new Device();
        d.setProductId(product.getId());
        Site site = request.siteCode() == null || request.siteCode().isBlank()
                ? defaultSite() : organizations.requireSite(request.siteCode());
        Asset asset = organizations.optionalAsset(request.assetCode());
        if (asset != null && !asset.getSiteId().equals(site.getId())) {
            throw ApiException.badRequest("ASSET_NOT_IN_SITE");
        }
        d.setSiteId(site.getId());
        d.setAssetId(asset == null ? null : asset.getId());
        d.setDeviceKey(keyPolicy.generate());
        d.setName(request.name());
        d.setSecretSalt(salt);
        d.setSecretHash(hasher.hash(secret, salt));
        d.setStatus(Device.ENABLED);
        d.setSecretUpdatedAt(OffsetDateTime.now(clock));
        devices.insert(d);

        Device saved = devices.selectById(d.getId());
        return new DeviceCreated(toViews(List.of(saved)).getFirst(), secret);
    }

    /** 「最近上报」的时间窗口：一小时。 */
    private static final long RECENT_WINDOW_MILLIS = 3_600_000L;

    /**
     * 分页列出设备，按 id 倒序，支持 {@link DeviceFilter} 的全部筛选。page 从 1 开始。
     * <p>
     * 产品、关键字、状态、创建时间在 SQL 中过滤（仍受租户拦截器限定）；productKey 指向不存在的产品抛 404。
     * 没有 online / reported 时走数据库分页。带 online 或 reported 时，它们依赖 Redis，只能：先从 SQL 取出全部匹配设备
     * （仅 id 与 deviceKey，不分页），批量读取在线状态与最近上报时间，内存中过滤再分页，因此 total 是过滤后的数量，
     * 视图只为当前页构建。Redis 不可用时抛 503「在线状态暂不可用」。
     * <p>
     * 注意：内存路径的开销是 O(设备数)（每次请求读取全部匹配设备的 Redis 状态）。设备规模到万级时，
     * 应改为维护在线集合（如 Redis Set / ZSet）后直接分页，不再逐设备读取。
     */
    public PageView<DeviceView> list(DeviceFilter filter, int page, int size) {
        return list(filter, null, page, size);
    }

    /**
     * 同 {@link #list(DeviceFilter, int, int)}，另按组织范围筛选（V0.6-A spec 3.2）：范围转为 {@code site_id} / {@code asset_id}
     * 条件，与其他 SQL 筛选、租户与授权范围拦截器组合在同一条设备查询中；online / reported 仍在其结果上走内存过滤。
     *
     * @param scope 由 {@code OrganizationScopeResolver} 解析的范围；null 表示不按组织筛选
     */
    public PageView<DeviceView> list(DeviceFilter filter, OrganizationScope scope, int page, int size) {
        return list(filter, scope, DeviceSort.ID_DESC, page, size);
    }

    /**
     * 同 {@link #list(DeviceFilter, OrganizationScope, int, int)}，另指定排序（V0.6-A）：{@link DeviceSort#NAME} 按名称升序、
     * deviceKey 兜底，否则按 id 倒序。online / reported 的内存路径保留 SQL 的顺序，因此排序对两条路径都生效。
     */
    public PageView<DeviceView> list(DeviceFilter filter, OrganizationScope scope, DeviceSort sort, int page, int size) {
        LambdaQueryWrapper<Device> query = filtered(filter, scope);
        order(query, sort);
        if (!filter.needsRedis()) {
            Page<Device> result = devices.selectPage(new Page<>(page, size), query);
            return new PageView<>(toViews(result.getRecords()), result.getTotal(), page, size);
        }
        return listWithRedisFilters(filter, query, page, size);
    }

    /**
     * 导出用（V0.6-B spec 4.2）：与 {@link #list(DeviceFilter, OrganizationScope, DeviceSort, int, int)} 同一筛选与排序，
     * 不分页，只取按序的设备 id。没有 online / reported 时先在 SQL 中计数，超过 {@code limit} 不再取 id（返回空列表，
     * 由调用方按 total 报错）；有 online / reported 时走与列表相同的内存筛选（Redis 不可用 503）。
     *
     * @param limit 行数上限；total 大于它时 ids 为空
     */
    public ExportIds exportIds(DeviceFilter filter, OrganizationScope scope, DeviceSort sort, int limit) {
        if (!filter.needsRedis()) {
            // 计数不带 ORDER BY（PostgreSQL 不允许聚合与未分组列的排序并存）
            long total = devices.selectCount(filtered(filter, scope));
            if (total > limit) {
                return new ExportIds(total, List.of());
            }
            LambdaQueryWrapper<Device> query = filtered(filter, scope);
            order(query, sort);
            query.select(Device::getId);
            return new ExportIds(total, devices.selectList(query).stream().map(Device::getId).toList());
        }
        LambdaQueryWrapper<Device> query = filtered(filter, scope);
        order(query, sort);
        List<Long> ids = redisFiltered(filter, query).matched().stream().map(Device::getId).toList();
        return new ExportIds(ids.size(), ids.size() > limit ? List.of() : ids);
    }

    /**
     * 导出用的按序设备 id。
     *
     * @param total 筛选后的设备数
     * @param ids   按列表顺序的设备 id；total 超过上限时为空
     */
    public record ExportIds(long total, List<Long> ids) {
    }

    /** 列表与导出共用的 SQL 筛选（产品、关键字、状态、创建时间、接入方式、组织范围），不含排序。产品不存在 404。 */
    private LambdaQueryWrapper<Device> filtered(DeviceFilter filter, OrganizationScope scope) {
        LambdaQueryWrapper<Device> query = new LambdaQueryWrapper<>();
        if (scope != null) {
            scope.applyTo(query);
        }
        if (filter.productKey() != null) {
            query.eq(Device::getProductId, productService.require(filter.productKey()).getId());
        }
        if (filter.keyword() != null) {
            String keyword = filter.keyword();
            query.and(q -> q.like(Device::getName, keyword).or().like(Device::getDeviceKey, keyword));
        }
        if (filter.status() != null) {
            query.eq(Device::getStatus, filter.status());
        }
        if (filter.createdFrom() != null) {
            query.ge(Device::getCreatedAt, utc(filter.createdFrom()));
        }
        if (filter.createdTo() != null) {
            query.lt(Device::getCreatedAt, utc(filter.createdTo()));
        }
        if (filter.access() != null) {
            // V0.4-D：GATEWAY = 已绑定网关（经网关接入），DIRECT = 未绑定网关
            if (filter.access() == DeviceFilter.Access.GATEWAY) {
                query.isNotNull(Device::getGatewayDeviceId);
            } else {
                query.isNull(Device::getGatewayDeviceId);
            }
        }
        return query;
    }

    /** 排序：{@link DeviceSort#NAME} 按名称升序、deviceKey 兜底，否则按 id 倒序。 */
    private static void order(LambdaQueryWrapper<Device> query, DeviceSort sort) {
        if (sort == DeviceSort.NAME) {
            query.orderByAsc(Device::getName).orderByAsc(Device::getDeviceKey);
        } else {
            query.orderByDesc(Device::getId);
        }
    }

    private static OffsetDateTime utc(long epochMillis) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    }

    /** online / reported 内存筛选的结果：按 SQL 顺序的匹配设备（只有 id 与 deviceKey），以及读到的在线状态与最近上报。 */
    private record RedisFiltered(List<Device> matched, Map<String, Presence> presence, Map<String, Long> lastReports) {
    }

    /**
     * 取 SQL 匹配的全部设备（只取 id 与 deviceKey，保留 SQL 顺序），批量读在线状态与最近上报，按 online / reported 过滤。
     *
     * @throws ApiException 503「在线状态暂不可用」：Redis 不可用
     */
    private RedisFiltered redisFiltered(DeviceFilter filter, LambdaQueryWrapper<Device> query) {
        query.select(Device::getId, Device::getDeviceKey, Device::getProductId);
        List<Device> rows = devices.selectList(query);
        Map<Long, AccessProtocol> protocols = filter.protocol() == null || rows.isEmpty() ? Map.of()
                : protocolsOf(products.selectBatchIds(rows.stream().map(Device::getProductId).distinct().toList()));
        List<String> deviceKeys = rows.stream().map(Device::getDeviceKey).toList();

        // 在线状态与最近上报都读：筛选用其一，页面视图直接复用这两份结果，不再二次读取 Redis
        Map<String, Presence> presenceByDevice;
        Map<String, Long> lastReports;
        try {
            presenceByDevice = presence.getAll(deviceKeys);
            lastReports = latest.lastReportTimes(deviceKeys);
        } catch (DataAccessException e) {
            log.warn("Redis unavailable for device list filters", e);
            throw ApiException.unavailable("PRESENCE_UNAVAILABLE");
        }

        long recentSince = clock.millis() - RECENT_WINDOW_MILLIS;
        List<Device> matched = rows.stream().filter(d -> {
            if (filter.online() != null) {
                Presence p = presenceByDevice.get(d.getDeviceKey());
                if ((p != null && p.online()) != filter.online()) {
                    return false;
                }
            }
            if (filter.protocol() != null) {
                AccessProtocol chosen = protocols.get(d.getProductId());
                AccessProtocol actual = AccessProtocol.actual(presenceByDevice.get(d.getDeviceKey()), chosen);
                if (filter.protocol() != (actual == null ? chosen : actual)) {
                    return false;
                }
            }
            if (filter.reported() != null) {
                Long last = lastReports.get(d.getDeviceKey());
                return switch (filter.reported()) {
                    case NEVER -> last == null;
                    case RECENT -> last != null && last >= recentSince;
                    case STALE -> last != null && last < recentSince;
                };
            }
            return true;
        }).toList();
        return new RedisFiltered(matched, presenceByDevice, lastReports);
    }

    /**
     * online / reported 筛选的内存路径：SQL 取全部匹配的 id 与 deviceKey，批量读 Redis，过滤后分页，只为当前页构建视图。
     * Redis 不可用时抛 503。
     */
    private PageView<DeviceView> listWithRedisFilters(DeviceFilter filter, LambdaQueryWrapper<Device> query,
                                                      int page, int size) {
        RedisFiltered r = redisFiltered(filter, query);
        List<Device> matched = r.matched();
        Map<String, Presence> presenceByDevice = r.presence();
        Map<String, Long> lastReports = r.lastReports();

        int from = (int) Math.min((long) (page - 1) * size, matched.size());
        int to = (int) Math.min((long) from + size, matched.size());
        List<Long> pageIds = matched.subList(from, to).stream().map(Device::getId).toList();
        Map<Long, Device> full = pageIds.isEmpty() ? Map.of()
                : devices.selectBatchIds(pageIds).stream().collect(Collectors.toMap(Device::getId, d -> d));
        List<Device> pageRows = pageIds.stream().map(full::get).filter(Objects::nonNull).toList();
        return new PageView<>(toViews(pageRows, presenceByDevice, lastReports), matched.size(), page, size);
    }

    /**
     * 查询单个设备（含在线状态与最近上报时间），不存在抛 404。
     */
    public DeviceView get(String deviceKey) {
        return toViews(List.of(require(deviceKey))).getFirst();
    }

    /**
     * 修改名称与启用状态。只更新这两列（以及更新时间），不会覆盖并发重置的密钥。事务内锁设备行：
     * 设备已退役一律 409 DEVICE_RETIRED（退役不可逆）；改为 DISABLED 时同一事务结束进行中的密钥轮换（CANCELLED / DISABLED）
     * 并清待生效密钥，进行中的固件升级同样 CANCELLED / DISABLED（令牌失效）。提交后，状态确有变化或结束了轮换时清除身份缓存（尽力而为，失败只记 WARN），使禁用 / 启用立即对鉴权生效。
     * 停用网关设备时另为其子设备写来源为该网关的下线（见 {@link #releaseChildrenPresence}）。
     */
    public DeviceView update(String deviceKey, UpdateDeviceRequest request) {
        Device d = require(deviceKey);
        List<String> children = new ArrayList<>();
        boolean evict = Boolean.TRUE.equals(tx.execute(status -> {
            children.clear();
            Device locked = lockFresh(d.getId());
            boolean statusChanged = !locked.getStatus().equals(request.status());
            boolean disabling = Device.DISABLED.equals(request.status());
            if (disabling && statusChanged) {
                // 停用网关：提交后为其子设备写来源为该网关的下线（绑定保留，终审 I2）
                children.addAll(childKeysOf(locked.getId()));
            }
            if (disabling) {
                OffsetDateTime now = OffsetDateTime.now(clock);
                activeRotations.end(locked.getId(), CredentialRotation.CANCELLED, CredentialRotation.REASON_DISABLED,
                        now);
                // 进行中的固件升级一并取消，令牌随之失效（V0.4-C）
                activeUpgrades.end(locked.getId(), OtaUpgrade.CANCELLED, OtaUpgrade.REASON_DISABLED, now);
            }
            // 只更新 name/status，避免用旧快照覆盖并发 reset-secret 写入的密钥
            devices.update(null, new LambdaUpdateWrapper<Device>()
                    .eq(Device::getId, locked.getId())
                    .set(Device::getName, request.name())
                    .set(Device::getStatus, request.status())
                    .set(Device::getUpdatedAt, OffsetDateTime.now(clock)));
            return statusChanged || disabling;
        }));
        if (evict) {
            bestEffort(deviceKey, "auth", () -> identityCache.evict(deviceKey));
            // 告警定时器按映射缓存里的设备状态判断是否开告警：停用 / 启用后本实例立即生效（V0.5-B）
            scopeCache.invalidate(deviceKey);
        }
        if (Device.DISABLED.equals(request.status())) {
            disconnector.disconnect(List.of(deviceKey), "device disabled");
        }
        releaseChildrenPresence(d.getTenantId(), deviceKey, children, "disabled");
        return toViews(List.of(require(deviceKey))).getFirst();
    }

    /** 网关设备的子设备 Key（跨授权范围：子设备可能不在调用者的范围内）。 */
    private List<String> childKeysOf(long gatewayId) {
        return AuthorizationContext.unscoped(() -> devices.selectChildKeys(gatewayId)).stream()
                .map(Device::getDeviceKey).toList();
    }

    /**
     * 网关停用或退役提交后（终审 I2），为其子设备发布一条 {@link SubDeviceUnboundEvent}（不是删除），由
     * {@link dev.conduit.server.device.gateway.GatewayPresenceCascade#onUnbound} 写来源为该网关的下线（source = unbind，
     * 尽力而为，失败只记 WARN），使子设备不停留在「经已停用网关在线」。绑定关系保留；之后经该网关的上报被绑定校验拒绝
     * （网关停用），子设备可直连上线。直连在线的子设备不受影响（下线按 via 匹配）。
     */
    private void releaseChildrenPresence(Long tenantId, String gatewayKey, List<String> children, String why) {
        if (children.isEmpty()) {
            return;
        }
        try {
            events.publishEvent(new SubDeviceUnboundEvent(tenantId, children, gatewayKey, false));
        } catch (RuntimeException e) {
            log.warn("Failed to publish sub-device offline after gateway {}: gateway={}: {}", why, gatewayKey,
                    e.toString());
            return;
        }
        log.info("Gateway {}, sub-devices set offline: gateway={}, count={}", why, gatewayKey, children.size());
    }

    /**
     * 事务内锁设备行并重新读取（取最新状态）；设备已被并发删除抛 404，已退役抛 409 DEVICE_RETIRED。
     * 锁顺序：设备行 → 轮换行。
     */
    private Device lockFresh(long deviceId) {
        Device locked = lockFreshAllowRetired(deviceId);
        if (Device.RETIRED.equals(locked.getStatus())) {
            throw retired();
        }
        return locked;
    }

    /** 事务内锁设备行并重新读取，不拒绝已退役设备（删除用）；设备不存在抛 404。 */
    private Device lockFreshAllowRetired(long deviceId) {
        if (devices.lockById(deviceId) == null) {
            throw ApiException.notFound("DEVICE_NOT_FOUND");
        }
        Device locked = devices.selectById(deviceId);
        if (locked == null) {
            throw ApiException.notFound("DEVICE_NOT_FOUND");
        }
        return locked;
    }

    private static ApiException retired() {
        return ApiException.conflict("DEVICE_RETIRED");
    }

    /** 查询设备的组织归属。 */
    public DeviceAssignmentView assignment(String deviceKey) {
        Device d = require(deviceKey);
        Site site = sites.selectById(d.getSiteId());
        Asset asset = d.getAssetId() == null ? null : organizations.optionalAssetById(d.getAssetId());
        return new DeviceAssignmentView(deviceKey, site.getCode(), asset == null ? null : asset.getCode());
    }

    /** 把设备移动到站点或站点内资产；产品归属不变。 */
    public DeviceAssignmentView assign(String deviceKey, AssignDeviceRequest request) {
        Device d = require(deviceKey);
        Site site = organizations.requireSite(request.siteCode());
        Asset asset = organizations.optionalAsset(request.assetCode());
        if (asset != null && !asset.getSiteId().equals(site.getId())) {
            throw ApiException.badRequest("ASSET_NOT_IN_SITE");
        }
        devices.update(null, new LambdaUpdateWrapper<Device>()
                .eq(Device::getId, d.getId())
                .set(Device::getSiteId, site.getId())
                .set(Device::getAssetId, asset == null ? null : asset.getId())
                .set(Device::getUpdatedAt, OffsetDateTime.now(clock)));
        // 告警规则的范围匹配按站点判断：设备换站点后立即失效映射缓存（V0.5-B spec 6.2）
        scopeCache.invalidate(deviceKey);
        return new DeviceAssignmentView(deviceKey, site.getCode(), asset == null ? null : asset.getCode());
    }

    /**
     * 重置设备密钥：生成新密钥与盐。设备已退役 409 DEVICE_RETIRED（否则会写回可匹配的哈希）。
     * 事务内锁设备行、结束进行中的轮换（CANCELLED / RESET，待生效密钥一并清空）、写新哈希与 secret_updated_at；
     * 提交后清除身份缓存（尽力而为：Redis 故障只记 WARN，不抛 500，避免新密钥已提交却丢失；旧密钥最长在一个缓存 TTL 内仍可能被接受）。
     * 返回新的明文密钥（仅此一次）。
     */
    public SecretView resetSecret(String deviceKey) {
        Device d = require(deviceKey);
        if (Device.RETIRED.equals(d.getStatus())) {
            throw retired();
        }
        String secret = keys.deviceSecret();
        String salt = hasher.newSalt();
        tx.executeWithoutResult(status -> {
            Device locked = lockFresh(d.getId());
            OffsetDateTime now = OffsetDateTime.now(clock);
            activeRotations.end(locked.getId(), CredentialRotation.CANCELLED, CredentialRotation.REASON_RESET, now);
            devices.update(null, new LambdaUpdateWrapper<Device>()
                    .eq(Device::getId, locked.getId())
                    .set(Device::getSecretHash, hasher.hash(secret, salt))
                    .set(Device::getSecretSalt, salt)
                    .set(Device::getSecretUpdatedAt, now)
                    .set(Device::getUpdatedAt, now));
        });
        bestEffort(deviceKey, "auth", () -> identityCache.evict(deviceKey));
        // 旧密钥建立的连接不再可信，断开后要用新密钥重连
        disconnector.disconnect(List.of(deviceKey), "secret reset");
        return new SecretView(deviceKey, secret);
    }

    /** 退役后当前密钥哈希与盐的占位值：不可能由任何口令算出，鉴权永不匹配。 */
    static final String RETIRED_HASH = "0".repeat(64);
    static final String RETIRED_SALT = "0".repeat(32);

    /**
     * 退役设备（不可逆）：事务内锁行，已退役 409 DEVICE_RETIRED；{@code status = RETIRED}、当前哈希与盐改为占位值、
     * 结束进行中的轮换（CANCELLED / RETIRED，清待生效列）与进行中的固件升级（CANCELLED / RETIRED）、写 retired_at 与 retired_by_name。提交后清身份缓存与在线状态
     * （尽力而为），断开它的 MQTT 连接，记一行 INFO（设备、操作人）。没能断开时上报进死信 DEVICE_DISABLED，下一次连接被拒。
     * 退役网关设备时另为其子设备写来源为该网关的下线（见 {@link #releaseChildrenPresence}）。
     */
    public DeviceView retire(AuthPrincipal actor, String deviceKey) {
        Device d = require(deviceKey);
        List<String> children = new ArrayList<>();
        tx.executeWithoutResult(status -> {
            children.clear();
            Device locked = lockFresh(d.getId());
            children.addAll(childKeysOf(locked.getId()));
            OffsetDateTime now = OffsetDateTime.now(clock);
            activeRotations.end(locked.getId(), CredentialRotation.CANCELLED, CredentialRotation.REASON_RETIRED, now);
            activeUpgrades.end(locked.getId(), OtaUpgrade.CANCELLED, OtaUpgrade.REASON_RETIRED, now);
            devices.update(null, new LambdaUpdateWrapper<Device>()
                    .eq(Device::getId, locked.getId())
                    .set(Device::getStatus, Device.RETIRED)
                    .set(Device::getSecretHash, RETIRED_HASH)
                    .set(Device::getSecretSalt, RETIRED_SALT)
                    .set(Device::getRetiredAt, now)
                    .set(Device::getRetiredByName, actor == null ? null : actor.username())
                    .set(Device::getUpdatedAt, now));
        });
        bestEffort(deviceKey, "auth", () -> identityCache.evict(deviceKey));
        bestEffort(deviceKey, "presence", () -> presence.delete(deviceKey));
        disconnector.disconnect(List.of(deviceKey), "device retired");
        scopeCache.invalidate(deviceKey);
        log.info("Device retired: deviceKey={}, operator={}", deviceKey, actor == null ? null : actor.username());
        releaseChildrenPresence(d.getTenantId(), deviceKey, children, "retired");
        return toViews(List.of(require(deviceKey))).getFirst();
    }

    /**
     * 删除设备。事务内锁行；退役设备同一事务把 deviceKey 写入保留表 device_key_tombstone（该 Key 永不复用），轮换记录随外键级联消失。
     * 删除网关设备时其子设备由外键置空而回到直连，提交后为这些子设备清身份缓存并发布一条 {@link SubDeviceUnboundEvent}。
     * 提交后尽力清理 Redis（身份缓存、最新值、在线状态），失败只记告警，不影响删除结果。InfluxDB 历史数据不删，随保留期过期。
     */
    public void delete(String deviceKey) {
        Device d = require(deviceKey);
        Long tenantId = d.getTenantId();
        // 网关设备的子设备：外键 on delete set null 使它们回到直连，须在同一事务内取出以便提交后清缓存、发布解绑事件
        List<String> freedChildren = tx.execute(status -> {
            Device locked = lockFreshAllowRetired(d.getId());
            if (Device.RETIRED.equals(locked.getStatus())) {
                tombstones.insert(locked.getDeviceKey(), TenantContext.require(), locked.getRetiredAt());
            }
            List<String> children = childKeysOf(locked.getId());
            devices.deleteById(locked.getId());
            return children;
        });
        if (freedChildren != null && !freedChildren.isEmpty()) {
            bestEffort(deviceKey, "auth", () -> identityCache.evictAll(freedChildren));
            events.publishEvent(new SubDeviceUnboundEvent(tenantId, freedChildren, deviceKey, true));
            log.info("Gateway deleted, sub-devices released: gateway={}, count={}", deviceKey, freedChildren.size());
        }
        scopeCache.invalidate(deviceKey);
        bestEffort(deviceKey, "auth", () -> identityCache.evict(deviceKey));
        disconnector.disconnect(List.of(deviceKey), "device deleted");
        bestEffort(deviceKey, "latest", () -> latest.delete(deviceKey));
        bestEffort(deviceKey, "presence", () -> presence.delete(deviceKey));
    }

    /**
     * 执行清理动作，Redis 异常只记录日志，不向上抛出。
     */
    private void bestEffort(String deviceKey, String keyName, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (DataAccessException e) {
            log.warn("Redis cleanup failed after device change: deviceKey={}, key={}", deviceKey, keyName, e);
        }
    }

    /**
     * 按 deviceKey 取当前租户的设备实体，不存在（含属于其他租户）抛 404。供其他服务复用。
     */
    public Device require(String deviceKey) {
        Device d = devices.selectOne(new LambdaQueryWrapper<Device>().eq(Device::getDeviceKey, deviceKey));
        if (d == null) {
            throw notFound(deviceKey);
        }
        return d;
    }

    /** 设备不存在与范围外共用的 404（文字只含请求的 Key，不泄露存在性）。 */
    private static ApiException notFound(String deviceKey) {
        return ApiException.notFound("DEVICE_NOT_FOUND", "named", deviceKey);
    }

    /**
     * 把一页设备实体转为响应视图（含在线状态、最近上报、网关信息等），供其他服务复用（如网关的子设备列表）。
     */
    public List<DeviceView> views(List<Device> list) {
        return toViews(list);
    }

    /**
     * 批量转为响应视图：产品标识、在线状态、最近上报时间都各用一次批量查询取得，避免逐个设备查询。
     */
    private List<DeviceView> toViews(List<Device> list) {
        if (list.isEmpty()) {
            return List.of();
        }
        List<String> deviceKeys = list.stream().map(Device::getDeviceKey).toList();
        return toViews(list, presence.getAll(deviceKeys), latest.lastReportTimes(deviceKeys));
    }

    /**
     * 用已经读好的在线状态与最近上报时间构建视图（筛选路径复用，避免再读一次 Redis）；产品标识、进行中的轮换与固件升级、
     * 所属站点与资产各批量查一次库（站点、资产按当前授权上下文查询，不可见的为 null）。
     */
    private List<DeviceView> toViews(List<Device> list, Map<String, Presence> presenceByDevice,
                                     Map<String, Long> lastReports) {
        if (list.isEmpty()) {
            return List.of();
        }
        List<Product> productRows = products.selectBatchIds(list.stream().map(Device::getProductId).distinct().toList());
        Map<Long, String> productKeys = productRows.stream()
                .collect(Collectors.toMap(Product::getId, Product::getProductKey));
        Map<Long, AccessProtocol> protocols = protocolsOf(productRows);
        // 进行中的轮换与固件升级：整页各一次查询
        List<Long> ids = list.stream().map(Device::getId).toList();
        Map<Long, ActiveRotationView> rotations = activeRotations.findActive(ids);
        Map<Long, ActiveUpgradeView> upgrades = activeUpgrades.findActive(ids);
        var authorization=dev.conduit.server.authorization.AuthorizationContext.current();
        // 所属站点与资产：整页各一次批量查询（站点也用于计算行级权限）
        List<Long> siteIds = list.stream().map(Device::getSiteId).filter(Objects::nonNull).distinct().toList();
        Map<Long, Site> siteById = siteIds.isEmpty() ? Map.of()
                : sites.selectBatchIds(siteIds).stream().collect(Collectors.toMap(Site::getId, s -> s));
        List<Long> assetIds = list.stream().map(Device::getAssetId).filter(Objects::nonNull).distinct().toList();
        Map<Long, Asset> assetById = assetIds.isEmpty() ? Map.of()
                : assets.selectBatchIds(assetIds).stream().collect(Collectors.toMap(Asset::getId, a -> a));
        // 所属网关：整页一次批量查询（按调用者的授权范围，网关不在范围内时视图里网关信息为空，hasGateway 仍为 true）
        List<Long> gatewayIds = list.stream().map(Device::getGatewayDeviceId).filter(Objects::nonNull).distinct().toList();
        Map<Long, Device> gateways = gatewayIds.isEmpty() ? Map.of()
                : devices.selectBatchIds(gatewayIds).stream().collect(Collectors.toMap(Device::getId, g -> g));
        return list.stream().map(d -> {
            Presence p = presenceByDevice.get(d.getDeviceKey());
            Device gateway = d.getGatewayDeviceId() == null ? null : gateways.get(d.getGatewayDeviceId());
            Site site=siteById.get(d.getSiteId());
            Asset asset = d.getAssetId() == null ? null : assetById.get(d.getAssetId());
            java.util.Set<String> permissions=null;
            if(authorization!=null) {
                permissions=dev.conduit.server.authorization.AuthorizationContext.permissions(site==null ? null : site.getProjectId(),d.getSiteId());
            }
            return new DeviceView(d.getDeviceKey(), d.getName(), productKeys.get(d.getProductId()), d.getStatus(),
                    p != null && p.online(), lastReports.get(d.getDeviceKey()), d.getCreatedAt(), permissions,
                    d.getSecretUpdatedAt(), rotations.get(d.getId()), d.getFirmwareVersion(),
                    d.getFirmwareChangedAt(), upgrades.get(d.getId()),
                    gateway == null ? null : gateway.getDeviceKey(), gateway == null ? null : gateway.getName(),
                    visibleOnlineVia(p, gateway),
                    d.getGatewayDeviceId() != null,
                    site == null ? null : site.getCode(), site == null ? null : site.getName(),
                    asset == null ? null : asset.getCode(), asset == null ? null : asset.getName(),
                    AccessProtocol.actual(p, protocols.get(d.getProductId())), protocols.get(d.getProductId()));
        }).toList();
    }

    private static Map<Long, AccessProtocol> protocolsOf(List<Product> rows) {
        return rows.stream().collect(Collectors.toMap(Product::getId, p -> AccessProtocol.valueOf(p.getProtocol())));
    }

    /**
     * 视图的在线来源：离线为 null，直连为 direct，经网关为 gateway:{Key}；
     * 经网关但网关不在调用者范围内（视图里查不到网关）时只返回 gateway，不透露网关 Key。
     */
    static String visibleOnlineVia(Presence p, Device visibleGateway) {
        if (p == null || !p.online()) {
            return null;
        }
        String via = p.via() == null ? PresenceStore.VIA_DIRECT : p.via();
        return visibleGateway == null && via.startsWith("gateway:") ? "gateway" : via;
    }

    private Site defaultSite() {
        Site site = sites.selectOne(new LambdaQueryWrapper<Site>().eq(Site::getIsDefault, true));
        if (site == null) {
            throw ApiException.notFound("SITE_NOT_FOUND", "defaultSite");
        }
        return site;
    }
}
