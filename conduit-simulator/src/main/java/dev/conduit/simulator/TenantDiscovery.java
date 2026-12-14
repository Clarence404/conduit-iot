package dev.conduit.simulator;

import dev.conduit.simulator.ConduitApiClient.DeviceSummary;
import dev.conduit.simulator.ConduitApiClient.ProductSummary;
import dev.conduit.simulator.ConduitApiClient.SubDeviceSummary;
import dev.conduit.simulator.ConduitApiClient.TenantSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 多租户发现（V0.2-R spec 5.1，启动时一次）：平台管理员列出启用中的租户，按 SIM_TENANTS 过滤后逐个进入，
 * 跳过排除的产品后，取物模型非空、解码器可生成的产品及其启用设备（每产品最多 maxDevicesPerProduct 台），重置这些设备的密钥，再退出租户。
 * 任一租户或产品失败只记 WARN，跳过它继续处理其他的。
 * <p>网关（V0.4-D）：开启时先处理网关产品（节点类型 GATEWAY）的启用设备，经子设备接口取名下启用的子设备，重置网关密钥后按网关模拟；
 * 这些子设备由网关代报，之后处理直连产品时既不作为直连设备模拟、也不重置其密钥。网关重置密钥失败则它的子设备照常直连。
 * 关闭时网关产品一律跳过，子设备照常直连。
 */
public final class TenantDiscovery {

    private static final Logger log = LoggerFactory.getLogger(TenantDiscovery.class);

    private TenantDiscovery() {
    }

    /**
     * 发现到的一个租户产品。
     *
     * @param format     按产品解码器选定的上报格式
     * @param properties 产品物模型的属性定义
     * @param devices    已重置密钥的设备凭据
     */
    public record DiscoveredProduct(String tenantCode, String productKey, String productName, PayloadFormat format,
                                    List<PropertyDef> properties, List<DeviceCredentials> devices) {
    }

    /**
     * 发现到的一台网关（V0.4-D）。
     *
     * @param credentials 已重置密钥的网关凭据
     * @param children    名下启用且模拟器能生成读数的子设备
     */
    public record DiscoveredGateway(String tenantCode, String productKey, String productName,
                                    DeviceCredentials credentials, List<DiscoveredChild> children) {
    }

    /**
     * 网关名下的一台子设备：它所属产品的上报格式与物模型（不重置密钥，由网关代报）。
     */
    public record DiscoveredChild(String deviceKey, String productKey, String productName, PayloadFormat format,
                                  List<PropertyDef> properties) {
    }

    /** 一次发现的结果：直连模拟的产品与网关。 */
    public record Discovery(List<DiscoveredProduct> products, List<DiscoveredGateway> gateways) {
    }

    /**
     * 发现要模拟的租户产品，不模拟网关（子设备照常直连），见 {@link #discoverAll}。
     */
    public static List<DiscoveredProduct> discover(ConduitApiClient platform, TenantFilter filter,
                                                   int maxDevicesPerProduct, Set<String> skipProductKeys,
                                                   Set<String> excludedProducts) {
        return discoverAll(platform, filter, maxDevicesPerProduct, skipProductKeys, excludedProducts, false).products();
    }

    /**
     * 发现要模拟的租户产品与网关。
     *
     * @param platform             已用平台管理员登录的客户端（发现过程中会进入、退出租户）
     * @param filter               模拟哪些租户
     * @param maxDevicesPerProduct 每产品最多模拟的设备数
     * @param skipProductKeys      跳过的产品（演示产品，由 DemoProvisioner 处理）
     * @param excludedProducts     排除的产品名称或 productKey（SIM_EXCLUDE_PRODUCTS），在读物模型与重置密钥之前判断
     * @param gatewaysEnabled      是否模拟网关（SIM_GATEWAYS_ENABLED）
     * @return 至少有一台设备的产品（按租户与产品的列表顺序）与网关
     */
    public static Discovery discoverAll(ConduitApiClient platform, TenantFilter filter, int maxDevicesPerProduct,
                                        Set<String> skipProductKeys, Set<String> excludedProducts,
                                        boolean gatewaysEnabled) {
        List<DiscoveredProduct> result = new ArrayList<>();
        List<DiscoveredGateway> gateways = new ArrayList<>();
        for (TenantSummary tenant : platform.listActiveTenants()) {
            if (!filter.includes(tenant.code())) {
                log.debug("Tenant {} is not in SIM_TENANTS, skipped", tenant.code());
                continue;
            }
            try {
                platform.enterTenant(tenant.code());
            } catch (RuntimeException e) {
                log.warn("Cannot enter tenant {} ({}), skipping it: {}", tenant.code(), tenant.name(), e.getMessage());
                continue;
            }
            try {
                List<DiscoveredGateway> tenantGateways = new ArrayList<>();
                List<DiscoveredProduct> products = discoverTenant(platform, tenant, maxDevicesPerProduct,
                        skipProductKeys, excludedProducts, gatewaysEnabled, tenantGateways);
                result.addAll(products);
                gateways.addAll(tenantGateways);
                log.info("Tenant {} ({}): {} products with {} devices and {} gateways to simulate", tenant.code(),
                        tenant.name(), products.size(), products.stream().mapToInt(p -> p.devices().size()).sum(),
                        tenantGateways.size());
            } catch (RuntimeException e) {
                log.warn("Discovery failed in tenant {} ({}), skipping it: {}", tenant.code(), tenant.name(),
                        e.getMessage());
            } finally {
                if (!leaveTenant(platform, tenant)) {
                    log.warn("Cannot restore the platform admin identity after tenant {}, "
                            + "stopping discovery with {} products found", tenant.code(), result.size());
                    return new Discovery(result, gateways);
                }
            }
        }
        return new Discovery(result, gateways);
    }

    /**
     * 退出租户；退出失败时客户端仍持有代入令牌，会让后续租户全部 403，所以改为用平台管理员账号重新登录换回自己的令牌。
     *
     * @return 客户端已恢复为平台管理员身份；退出与重新登录都失败时为 false（调用方应停止发现）
     */
    private static boolean leaveTenant(ConduitApiClient platform, TenantSummary tenant) {
        try {
            platform.exitTenant();
            return true;
        } catch (RuntimeException e) {
            log.warn("Cannot exit tenant {}, logging in again as the platform admin: {}", tenant.code(),
                    e.getMessage());
        }
        try {
            platform.relogin();
            return true;
        } catch (RuntimeException e) {
            log.warn("Platform admin re-login failed: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 在已进入的租户内发现产品与网关（网关加入 gateways）；单个产品失败只记 WARN 并跳过。
     * 先处理网关产品，得到要由网关代报的子设备，再处理直连产品时跳过它们。
     */
    private static List<DiscoveredProduct> discoverTenant(ConduitApiClient platform, TenantSummary tenant,
                                                          int maxDevicesPerProduct, Set<String> skipProductKeys,
                                                          Set<String> excludedProducts, boolean gatewaysEnabled,
                                                          List<DiscoveredGateway> gateways) {
        List<ProductSummary> all = platform.listProducts();
        Map<String, List<PropertyDef>> propertyCache = new HashMap<>();
        Set<String> boundKeys = new HashSet<>();
        if (gatewaysEnabled) {
            Map<String, ProductSummary> byKey = new HashMap<>();
            all.forEach(p -> byKey.put(p.productKey(), p));
            for (ProductSummary product : all) {
                if (!product.gateway() || skipProductKeys.contains(product.productKey())) {
                    continue;
                }
                if (excludedProducts.contains(product.name()) || excludedProducts.contains(product.productKey())) {
                    log.info("Gateway product {} ({}) in tenant {} is in SIM_EXCLUDE_PRODUCTS, not simulated",
                            product.productKey(), product.name(), tenant.code());
                    continue;
                }
                try {
                    discoverGateways(platform, tenant, product, maxDevicesPerProduct, byKey, skipProductKeys,
                            excludedProducts, propertyCache, boundKeys, gateways);
                } catch (RuntimeException e) {
                    log.warn("Skipping gateway product {} ({}) in tenant {}: {}", product.productKey(),
                            product.name(), tenant.code(), e.getMessage());
                }
            }
        }
        List<DiscoveredProduct> products = new ArrayList<>();
        for (ProductSummary product : all) {
            if (product.gateway()) {
                log.debug("Product {} is a gateway product, not simulated as direct devices", product.productKey());
                continue;
            }
            if (skipProductKeys.contains(product.productKey())) {
                log.debug("Product {} is the demo product, simulated by the demo flow", product.productKey());
                continue;
            }
            if (excludedProducts.contains(product.name()) || excludedProducts.contains(product.productKey())) {
                log.info("Product {} ({}) in tenant {} is in SIM_EXCLUDE_PRODUCTS, not simulated and secrets untouched",
                        product.productKey(), product.name(), tenant.code());
                continue;
            }
            if (product.propertyCount() == 0) {
                log.debug("Product {} ({}) has no thing model, skipped", product.productKey(), product.name());
                continue;
            }
            Optional<PayloadFormat> format = PayloadFormat.fromCodec(product.codec());
            if (format.isEmpty()) {
                log.warn("Product {} ({}) uses codec {} which the simulator cannot produce, skipped",
                        product.productKey(), product.name(), product.codec());
                continue;
            }
            try {
                List<PropertyDef> properties = propertyCache.computeIfAbsent(product.productKey(), platform::properties);
                boolean pvModel = PointClassifier.isPvModel(properties);
                if (properties.stream().noneMatch(p -> PointClassifier.classify(p, pvModel) != PointKind.SKIP)) {
                    log.debug("Product {} has no property the simulator can generate, skipped", product.productKey());
                    continue;
                }
                List<DeviceCredentials> devices = new ArrayList<>();
                for (DeviceSummary device : platform.listEnabledDevices(product.productKey(), maxDevicesPerProduct)) {
                    if (boundKeys.contains(device.deviceKey())) {
                        log.debug("Device {} is reported by its gateway, not simulated directly", device.deviceKey());
                        continue;
                    }
                    try {
                        devices.add(platform.resetSecret(product.productKey(), device.deviceKey()));
                    } catch (RuntimeException e) {
                        // 已重置的设备旧密钥已失效，必须保留它们的新密钥；只跳过失败的这一台
                        log.warn("Cannot reset the secret of device {} (product {}), skipping the device: {}",
                                device.deviceKey(), product.productKey(), e.getMessage());
                    }
                }
                if (devices.isEmpty()) {
                    log.debug("Product {} has no enabled direct device, skipped", product.productKey());
                    continue;
                }
                products.add(new DiscoveredProduct(tenant.code(), product.productKey(), product.name(), format.get(),
                        properties, devices));
            } catch (RuntimeException e) {
                log.warn("Skipping product {} ({}) in tenant {}: {}", product.productKey(), product.name(),
                        tenant.code(), e.getMessage());
            }
        }
        return products;
    }

    /**
     * 处理一个网关产品的启用设备（最多 maxDevicesPerProduct 台）：取名下启用的子设备并解析它们的产品格式与物模型，
     * 再重置网关密钥；成功后网关加入 gateways、它名下的全部启用子设备加入 boundKeys（之后不再直连模拟）。
     * 单台网关失败只记 WARN，它的子设备照常直连。
     */
    private static void discoverGateways(ConduitApiClient platform, TenantSummary tenant, ProductSummary product,
                                         int maxDevicesPerProduct, Map<String, ProductSummary> byKey,
                                         Set<String> skipProductKeys, Set<String> excludedProducts,
                                         Map<String, List<PropertyDef>> propertyCache, Set<String> boundKeys,
                                         List<DiscoveredGateway> gateways) {
        for (DeviceSummary device : platform.listEnabledDevices(product.productKey(), maxDevicesPerProduct)) {
            try {
                List<SubDeviceSummary> enabled = platform.listSubDevices(device.deviceKey()).stream()
                        .filter(c -> "ENABLED".equals(c.status())).toList();
                List<DiscoveredChild> children = new ArrayList<>();
                for (SubDeviceSummary child : enabled) {
                    child(platform, byKey.get(child.productKey()), child, skipProductKeys, excludedProducts,
                            propertyCache).ifPresent(children::add);
                }
                DeviceCredentials credentials = platform.resetSecret(product.productKey(), device.deviceKey());
                enabled.forEach(c -> boundKeys.add(c.deviceKey()));
                gateways.add(new DiscoveredGateway(tenant.code(), product.productKey(), product.name(), credentials,
                        children));
            } catch (RuntimeException e) {
                log.warn("Skipping gateway {} (product {}) in tenant {}, its sub-devices run direct: {}",
                        device.deviceKey(), product.productKey(), tenant.code(), e.getMessage());
            }
        }
    }

    /**
     * 解析一台子设备的产品；产品未知、属于演示产品或被排除、没有物模型、解码器不支持或没有可生成的属性时为空
     * （网关不代报它，它也不会被直连模拟）。
     */
    private static Optional<DiscoveredChild> child(ConduitApiClient platform, ProductSummary product,
                                                   SubDeviceSummary child, Set<String> skipProductKeys,
                                                   Set<String> excludedProducts,
                                                   Map<String, List<PropertyDef>> propertyCache) {
        if (product == null || product.gateway() || skipProductKeys.contains(product.productKey())
                || excludedProducts.contains(product.name()) || excludedProducts.contains(product.productKey())
                || product.propertyCount() == 0) {
            log.debug("Sub-device {} (product {}) is not simulated by its gateway", child.deviceKey(),
                    child.productKey());
            return Optional.empty();
        }
        Optional<PayloadFormat> format = PayloadFormat.fromCodec(product.codec());
        if (format.isEmpty()) {
            log.debug("Sub-device {} uses codec {} which the simulator cannot produce", child.deviceKey(),
                    product.codec());
            return Optional.empty();
        }
        List<PropertyDef> properties = propertyCache.computeIfAbsent(product.productKey(), platform::properties);
        boolean pvModel = PointClassifier.isPvModel(properties);
        if (properties.stream().noneMatch(p -> PointClassifier.classify(p, pvModel) != PointKind.SKIP)) {
            return Optional.empty();
        }
        return Optional.of(new DiscoveredChild(child.deviceKey(), product.productKey(), product.name(), format.get(),
                properties));
    }
}
