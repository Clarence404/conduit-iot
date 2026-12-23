package dev.conduit.server.device.gateway;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceDtos.DeviceView;
import dev.conduit.server.device.DeviceIdentityCache;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.device.gateway.GatewayDtos.BindResult;
import dev.conduit.server.device.gateway.GatewayDtos.UnbindResult;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.web.ApiException;
import dev.conduit.server.web.PageView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 网关与子设备的绑定管理（V0.4-D，spec 5.2）：绑定、解绑、列出网关的子设备。
 * <p>约束：被指向的设备必须属于 GATEWAY 产品（否则 400 NOT_A_GATEWAY）；GATEWAY 产品的设备不能作为子设备、
 * 也不能绑定到自己（400 GATEWAY_CANNOT_BE_CHILD，无多级）；一台子设备最多一个网关（已绑在别的网关 409 ALREADY_BOUND，
 * 须先从原网关解绑，不支持直接改绑）；每台网关最多 {@value #MAX_SUB_DEVICES} 台子设备（400 TOO_MANY_SUB_DEVICES）。
 * 绑定同一网关的设备重复绑定是空操作。整个请求全有或全无：任一子设备不满足条件则整批不绑定。
 * <p>并发：绑定在事务内先锁网关设备行再计数，使同一网关的并发绑定串行，上限不会被突破；
 * 子设备的占用靠条件 UPDATE（{@code gateway_device_id is null}）兜底。
 * <p>范围：网关与子设备都经受租户与授权范围限定的查询取得，范围外与不存在一样返回 404；上限计数则不受范围限定。
 * <p>提交后：清子设备的身份缓存（绑定关系是缓存的一部分，旧网关须立即失去代理权），并为本次被解绑的子设备发布一条
 * {@link SubDeviceUnboundEvent}（缓存清除失败只记 WARN，缓存最长在一个 TTL 内过时）。
 */
@Service
public class GatewayBindingService {

    private static final Logger log = LoggerFactory.getLogger(GatewayBindingService.class);

    /** 每台网关的子设备数上限。 */
    public static final int MAX_SUB_DEVICES = 200;

    private final DeviceMapper devices;
    private final ProductMapper products;
    private final DeviceService deviceService;
    private final DeviceIdentityCache identityCache;
    private final ApplicationEventPublisher events;
    private final TransactionTemplate tx;
    private final Clock clock;

    public GatewayBindingService(DeviceMapper devices, ProductMapper products, DeviceService deviceService,
                                 DeviceIdentityCache identityCache, ApplicationEventPublisher events,
                                 TransactionTemplate tx, Clock clock) {
        this.devices = devices;
        this.products = products;
        this.deviceService = deviceService;
        this.identityCache = identityCache;
        this.events = events;
        this.tx = tx;
        this.clock = clock;
    }

    /** 事务内的变更结果：实际改变的子设备 deviceKey（提交后据此清缓存、发事件）。 */
    private record Changed(List<String> keys) {
    }

    /**
     * 把一批设备绑定为网关的子设备。
     *
     * @param gatewayKey 网关设备的 deviceKey
     * @param childKeys  子设备 deviceKey（去重后 1～{@value #MAX_SUB_DEVICES} 个）
     * @return 本次新绑定的台数（已绑定在该网关的不计入）
     * @throws ApiException 404 网关或任一子设备不存在 / 范围外；400 NOT_A_GATEWAY、GATEWAY_CANNOT_BE_CHILD、
     *                      TOO_MANY_SUB_DEVICES；409 ALREADY_BOUND
     */
    public BindResult bind(String gatewayKey, List<String> childKeys) {
        List<String> keys = normalize(childKeys);
        Device gateway = requireGateway(gatewayKey);
        Changed changed = tx.execute(status -> {
            // 先锁网关行：同一网关的并发绑定串行，下面的计数才可信
            if (devices.lockById(gateway.getId()) == null) {
                throw ApiException.legacyNotFound("设备不存在: " + gatewayKey);
            }
            List<Device> children = loadChildren(keys);
            Map<Long, String> nodeTypes = nodeTypes(children);
            List<Device> toBind = new ArrayList<>();
            for (Device child : children) {
                if (child.getId().equals(gateway.getId()) || Product.GATEWAY.equals(nodeTypes.get(child.getProductId()))) {
                    throw ApiException.legacy(HttpStatus.BAD_REQUEST, "网关设备不能作为子设备: " + child.getDeviceKey(),
                            "GATEWAY_CANNOT_BE_CHILD");
                }
                if (child.getGatewayDeviceId() == null) {
                    toBind.add(child);
                } else if (!child.getGatewayDeviceId().equals(gateway.getId())) {
                    throw ApiException.legacy(HttpStatus.CONFLICT,
                            "设备已绑定到其他网关，请先从原网关解绑: " + child.getDeviceKey(), "ALREADY_BOUND");
                }
            }
            if (toBind.isEmpty()) {
                return new Changed(List.of());
            }
            if (AuthorizationContext.unscoped(() -> devices.countChildren(gateway.getId())) + toBind.size() > MAX_SUB_DEVICES) {
                throw tooMany();
            }
            List<Long> ids = toBind.stream().map(Device::getId).toList();
            int updated = devices.update(null, new LambdaUpdateWrapper<Device>()
                    .in(Device::getId, ids)
                    .isNull(Device::getGatewayDeviceId)
                    .set(Device::getGatewayDeviceId, gateway.getId())
                    .set(Device::getUpdatedAt, OffsetDateTime.now(clock)));
            if (updated != ids.size()) {
                // 读到之后、更新之前被并发绑定到别的网关：整批回滚
                throw ApiException.legacy(HttpStatus.CONFLICT, "设备刚被绑定到其他网关，请重试", "ALREADY_BOUND");
            }
            return new Changed(toBind.stream().map(Device::getDeviceKey).toList());
        });
        evictCache(gatewayKey, changed.keys());
        return new BindResult(changed.keys().size());
    }

    /**
     * 把一批设备从网关解绑（回到直连）。不在该网关下的设备是空操作。
     *
     * @return 本次实际解除的台数
     * @throws ApiException 404 网关或任一设备不存在 / 范围外；400 NOT_A_GATEWAY
     */
    public UnbindResult unbind(String gatewayKey, List<String> childKeys) {
        List<String> keys = normalize(childKeys);
        Device gateway = requireGateway(gatewayKey);
        Changed changed = tx.execute(status -> {
            if (devices.lockById(gateway.getId()) == null) {
                throw ApiException.legacyNotFound("设备不存在: " + gatewayKey);
            }
            List<Device> bound = loadChildren(keys).stream()
                    .filter(c -> gateway.getId().equals(c.getGatewayDeviceId())).toList();
            if (bound.isEmpty()) {
                return new Changed(List.of());
            }
            devices.update(null, new LambdaUpdateWrapper<Device>()
                    .in(Device::getId, bound.stream().map(Device::getId).toList())
                    .eq(Device::getGatewayDeviceId, gateway.getId())
                    .set(Device::getGatewayDeviceId, null)
                    .set(Device::getUpdatedAt, OffsetDateTime.now(clock)));
            return new Changed(bound.stream().map(Device::getDeviceKey).toList());
        });
        evictCache(gatewayKey, changed.keys());
        if (!changed.keys().isEmpty()) {
            events.publishEvent(new SubDeviceUnboundEvent(gateway.getTenantId(), changed.keys(), gatewayKey, false));
        }
        return new UnbindResult(changed.keys().size());
    }

    /**
     * 分页列出网关的子设备（按 id 倒序），范围内可见的才返回；设备不是网关 400 NOT_A_GATEWAY，不存在 / 范围外 404。
     */
    public PageView<DeviceView> children(String gatewayKey, int page, int size) {
        Device gateway = requireGateway(gatewayKey);
        Page<Device> result = devices.selectPage(new Page<>(page, size), new LambdaQueryWrapper<Device>()
                .eq(Device::getGatewayDeviceId, gateway.getId()).orderByDesc(Device::getId));
        return new PageView<>(deviceService.views(result.getRecords()), result.getTotal(), page, size);
    }

    /** 取网关设备（404 / 范围由查询保证），并确认其产品是 GATEWAY 类型。 */
    private Device requireGateway(String gatewayKey) {
        Device gateway = deviceService.require(gatewayKey);
        Product product = products.selectById(gateway.getProductId());
        if (product == null || !Product.GATEWAY.equals(product.getNodeType())) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "设备不是网关: " + gatewayKey, "NOT_A_GATEWAY");
        }
        return gateway;
    }

    /** 去重并校验请求里的 deviceKey 列表：非空、无空白项、不超过上限。 */
    private static List<String> normalize(List<String> childKeys) {
        if (childKeys == null || childKeys.isEmpty()) {
            throw ApiException.legacyBadRequest("deviceKeys 不能为空");
        }
        Set<String> keys = new LinkedHashSet<>();
        for (String key : childKeys) {
            if (key == null || key.isBlank()) {
                throw ApiException.legacyBadRequest("deviceKeys 含空白项");
            }
            keys.add(key.trim());
        }
        if (keys.size() > MAX_SUB_DEVICES) {
            throw tooMany();
        }
        return List.copyOf(keys);
    }

    private static ApiException tooMany() {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, "每台网关最多 " + MAX_SUB_DEVICES + " 台子设备",
                "TOO_MANY_SUB_DEVICES");
    }

    /** 按 deviceKey 读出设备（受租户与授权范围限定）；任一不存在或范围外抛 404，不区分原因。 */
    private List<Device> loadChildren(List<String> keys) {
        List<Device> found = devices.selectList(new LambdaQueryWrapper<Device>().in(Device::getDeviceKey, keys));
        if (found.size() != keys.size()) {
            Set<String> have = found.stream().map(Device::getDeviceKey).collect(Collectors.toSet());
            String missing = keys.stream().filter(k -> !have.contains(k)).findFirst().orElse("");
            throw ApiException.legacyNotFound("设备不存在: " + missing);
        }
        return found;
    }

    /** 这批设备所属产品的节点类型（产品 id → DIRECT / GATEWAY）。 */
    private Map<Long, String> nodeTypes(List<Device> list) {
        List<Long> productIds = list.stream().map(Device::getProductId).distinct().toList();
        return products.selectBatchIds(productIds).stream()
                .collect(Collectors.toMap(Product::getId, Product::getNodeType));
    }

    /** 提交后清子设备的身份缓存；Redis 故障只记 WARN（缓存最长一个 TTL 后自然过期）。 */
    private void evictCache(String gatewayKey, List<String> childKeys) {
        if (childKeys.isEmpty()) {
            return;
        }
        try {
            identityCache.evictAll(childKeys);
        } catch (DataAccessException e) {
            log.warn("Failed to evict identity cache after sub-device binding change: gateway={}, count={}",
                    gatewayKey, childKeys.size(), e);
        }
    }
}
