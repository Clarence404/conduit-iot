package dev.conduit.simulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 组装各租户产品的模拟设备：平台管理员密码为空时什么也不做（只模拟演示产品）；否则登录平台管理员，
 * 经 {@link TenantDiscovery} 发现产品，为每台设备配上按物模型生成读数的 {@link ThingModelReadingSource}。
 */
public final class SimulationPlanner {

    private static final Logger log = LoggerFactory.getLogger(SimulationPlanner.class);

    private SimulationPlanner() {
    }

    /**
     * 各租户产品的模拟设备。
     *
     * @param clients         创建平台管理员客户端（密码为空时不会调用）
     * @param demoProductKeys 演示产品 Key，发现时跳过
     * @return 设备列表；未开启多租户模拟或平台管理员登录失败时为空列表（登录失败记 WARN）
     */
    public static List<SimulatedDevice> tenantDevices(SimulatorConfig config, Supplier<ConduitApiClient> clients,
                                                      Set<String> demoProductKeys) {
        if (!config.multiTenant()) {
            log.info("SIM_PLATFORM_PASSWORD is empty: simulating only the demo product '{}'", config.productName());
            return List.of();
        }
        try (ConduitApiClient platform = clients.get()) {
            return plan(config, platform, demoProductKeys);
        }
    }

    /** 用平台管理员客户端发现并组装设备；登录失败返回空列表。 */
    private static List<SimulatedDevice> plan(SimulatorConfig config, ConduitApiClient platform,
                                              Set<String> demoProductKeys) {
        try {
            platform.login(config.platformUsername(), config.platformPassword());
        } catch (RuntimeException e) {
            log.warn("Platform admin {} cannot log in, simulating only the demo product: {}",
                    config.platformUsername(), e.getMessage());
            return List.of();
        }
        ZoneId zone = ZoneId.systemDefault();
        List<SimulatedDevice> devices = new ArrayList<>();
        for (TenantDiscovery.DiscoveredProduct product : TenantDiscovery.discover(platform, config.tenants(),
                config.maxDevicesPerProduct(), demoProductKeys, config.excludedProducts())) {
            Set<String> intermittent = intermittentKeys(product.devices(), product.properties(),
                    config.intermittentDevicesPerProduct());
            Set<String> rejecting = rejectingKeys(product.productName(), product.devices());
            Set<String> failingInstall = failingInstallKeys(product.productName(), product.devices());
            Set<String> overheating = overheatingKeys(product.productName(), product.devices());
            for (DeviceCredentials credentials : product.devices()) {
                DeviceOverrides overrides = new DeviceOverrides(pacMax(product.properties()));
                if (overheating.contains(credentials.deviceKey())) {
                    overrides.setOverheating(credentials.deviceKey());
                }
                ReadingSource base = new ThingModelReadingSource(product.properties(), credentials.deviceKey(), zone);
                devices.add(new SimulatedDevice(credentials, product.format(),
                        overrides.wrap(base, product.productName()), product.productName(), overrides,
                        intermittent.contains(credentials.deviceKey()),
                        rejecting.contains(credentials.deviceKey()),
                        failingInstall.contains(credentials.deviceKey())));
            }
            if (!overheating.isEmpty()) {
                log.info("Overheating (oilTemp 92-95 for 4 of every 10 min) devices of product '{}': {}",
                        product.productName(), overheating);
            }
            if (!intermittent.isEmpty()) {
                log.info("Intermittent (8 min online / 2 min offline) devices of product '{}': {}",
                        product.productName(), intermittent);
            }
            log.info("Simulating {} devices of product '{}' ({}) in tenant {} with {} payloads",
                    product.devices().size(), product.productName(), product.productKey(), product.tenantCode(),
                    product.format().codec());
        }
        return devices;
    }

    /**
     * 挑选「间歇在线」设备：产品至少有一个可写属性时，取设备 Key 排序最后的 count 台；否则、或 count 不大于 0 时为空。
     * 最后一台与 V14 演示数据预置期望值的设备一致，离线时设期望值即可演示上线补发。
     */
    static Set<String> intermittentKeys(List<DeviceCredentials> devices, List<PropertyDef> properties, int count) {
        if (count <= 0 || properties.stream().noneMatch(PropertyDef::writable)) {
            return Set.of();
        }
        List<String> keys = devices.stream().map(DeviceCredentials::deviceKey).sorted().toList();
        return new java.util.LinkedHashSet<>(keys.subList(Math.max(0, keys.size() - count), keys.size()));
    }

    /** 演示「绕组温度 > 90 ℃ 持续 3 分钟」告警规则（V23）的产品。 */
    static final String OVERHEATING_PRODUCT = "变压器温控器";

    /**
     * 挑选「周期越限」设备：产品为「变压器温控器」时取设备 Key 排序第一台（最后一台是间歇在线设备，互不重叠），其他产品为空。
     * 正常工况绕组温度不超过约 65 ℃，没有这台设备时演示规则永远不会触发。
     */
    static Set<String> overheatingKeys(String productName, List<DeviceCredentials> devices) {
        if (!OVERHEATING_PRODUCT.equals(productName)) {
            return Set.of();
        }
        return devices.stream().map(DeviceCredentials::deviceKey).min(String::compareTo)
                .map(Set::of).orElse(Set.of());
    }

    /** 演示「设备拒绝」在线轮换的产品。 */
    static final String ROTATION_REJECTING_PRODUCT = "光伏逆变器";

    /**
     * 挑选恒拒绝在线轮换的设备：产品为「光伏逆变器」时取设备 Key 排序第一台（与 V17 演示批量轮换任务里被拒的那台一致），
     * 其他产品为空。
     */
    static Set<String> rejectingKeys(String productName, List<DeviceCredentials> devices) {
        if (!ROTATION_REJECTING_PRODUCT.equals(productName)) {
            return Set.of();
        }
        return devices.stream().map(DeviceCredentials::deviceKey).min(String::compareTo)
                .map(Set::of).orElse(Set.of());
    }

    /**
     * 挑选 OTA 安装恒失败的设备（V0.4-C 演示「存储空间不足」）：产品为「光伏逆变器」时取设备 Key 排序第二台
     * （第一台已用于演示拒绝轮换；与 V19 演示批量升级任务里失败的那台一致），不足两台或其他产品为空。
     */
    static Set<String> failingInstallKeys(String productName, List<DeviceCredentials> devices) {
        if (!ROTATION_REJECTING_PRODUCT.equals(productName)) {
            return Set.of();
        }
        return devices.stream().map(DeviceCredentials::deviceKey).sorted().skip(1).findFirst()
                .map(Set::of).orElse(Set.of());
    }

    /** 物模型中 pac 测点的上限，供逆变器有功限值换算；没有则为 null。 */
    private static Double pacMax(List<PropertyDef> properties) {
        return properties.stream().filter(p -> "pac".equals(p.identifier())).map(PropertyDef::maxValue)
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }
}
