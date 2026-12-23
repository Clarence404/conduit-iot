package dev.conduit.server.telemetry;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.authorization.ScopeAccess;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.telemetry.LatestBatchDtos.DeviceLatest;
import dev.conduit.server.telemetry.LatestBatchDtos.Item;
import dev.conduit.server.telemetry.LatestBatchDtos.LatestBatchRequest;
import dev.conduit.server.telemetry.LatestBatchDtos.LatestBatchView;
import dev.conduit.server.telemetry.LatestBatchDtos.ValueView;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 多设备最新值（V0.6-A spec 4.1）：仪表盘与资产工作台一次取多台设备的若干属性。
 * <ol>
 *   <li>校验条目数（1～200）与每项属性数（1～16）、属性标识格式，同一 deviceKey 合并属性；</li>
 *   <li>一条 SQL 按 Key 查设备：租户拦截器与范围拦截器（{@code telemetry.latest.read}）过滤，查不到的——不存在、其他租户、
 *       无权——一律进 {@code missing}，不区分，避免探测；</li>
 *   <li>物模型经 {@link ThingModelCache} 补名称、单位、小数位、类型与枚举文字；</li>
 *   <li>只用查出的 Key 一次 pipeline 读 Redis 最新值、一次读在线状态（先 PostgreSQL 后 Redis）。</li>
 * </ol>
 * 模型外的属性（含没有物模型的产品）照常返回 Redis 里的原值，元数据为 null、名称取标识（与单台 {@code /latest} 一致，
 * 2026-12-16 裁定覆盖 spec 4.1 原文）；无样本的属性 {@code value} / {@code ts} 为 null（null = 未上报，不补 0）。Redis 不可用时 503
 * {@code LATEST_UNAVAILABLE}，不返回全 null。
 */
@Service
public class LatestBatchService {

    private static final Logger log = LoggerFactory.getLogger(LatestBatchService.class);

    /** 网关登记的权限码：设备按它的范围查询。 */
    static final String PERMISSION = "telemetry.latest.read";
    /** 一次请求的条目上限。 */
    static final int MAX_ITEMS = 200;
    /** 每个条目的属性上限。 */
    static final int MAX_PROPERTIES = 16;
    /** deviceKey 最大长度（同 {@code DeviceKeyRules} 的 32 位上限；不套完整格式，旧 Key 照常可查）。 */
    static final int MAX_DEVICE_KEY_LENGTH = 32;
    /** 属性标识格式（同物模型）。 */
    private static final Pattern IDENTIFIER = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,63}$");

    private final DeviceMapper devices;
    private final ProductMapper products;
    private final ThingModelCache thingModels;
    private final LatestValueStore latest;
    private final PresenceStore presence;

    public LatestBatchService(DeviceMapper devices, ProductMapper products, ThingModelCache thingModels,
                              LatestValueStore latest, PresenceStore presence) {
        this.devices = devices;
        this.products = products;
        this.thingModels = thingModels;
        this.latest = latest;
        this.presence = presence;
    }

    /**
     * 读取多台设备的最新值。
     *
     * @param request 请求；null 视为请求体为空
     * @return 可见设备按请求中首次出现的顺序，查不到的 Key 按请求顺序放进 missing
     * @throws ApiException 400 请求不合法（{@code TOO_MANY_ITEMS} / {@code TOO_MANY_PROPERTIES} / {@code INVALID_REQUEST}），
     *                      503 {@code LATEST_UNAVAILABLE}（Redis 不可用）
     */
    public LatestBatchView read(LatestBatchRequest request) {
        Map<String, Set<String>> wanted = validate(request);
        List<String> keys = List.copyOf(wanted.keySet());
        // 先 PostgreSQL：受租户与范围过滤的查询决定哪些 Key 可见，之后只用查出的 Key 访问 Redis
        List<Device> found = ScopeAccess.withPermission(PERMISSION, () -> devices.selectList(new LambdaQueryWrapper<Device>()
                .select(Device::getId, Device::getProductId, Device::getDeviceKey, Device::getName)
                .in(Device::getDeviceKey, keys)));
        Map<String, Device> byKey = found.stream().collect(Collectors.toMap(Device::getDeviceKey, d -> d, (a, b) -> a));
        List<String> visible = keys.stream().filter(byKey::containsKey).toList();
        List<String> missing = keys.stream().filter(k -> !byKey.containsKey(k)).toList();
        if (visible.isEmpty()) {
            return new LatestBatchView(List.of(), missing);
        }
        Map<Long, Map<String, PropertySpec>> models = models(found);

        Map<String, Map<String, LatestValue>> values;
        Map<String, Presence> online;
        try {
            values = latest.getMany(visible);
            online = presence.getAll(visible);
        } catch (DataAccessException e) {
            log.warn("Latest batch read failed: Redis unavailable ({} devices): {}", visible.size(), e.toString());
            throw ApiException.legacy(HttpStatus.SERVICE_UNAVAILABLE, "最新值暂不可用，请稍后重试", "LATEST_UNAVAILABLE");
        }

        List<DeviceLatest> items = new ArrayList<>(visible.size());
        for (String key : visible) {
            Device d = byKey.get(key);
            Map<String, PropertySpec> model = models.getOrDefault(d.getProductId(), Map.of());
            Map<String, LatestValue> deviceValues = values.getOrDefault(key, Map.of());
            List<ValueView> views = wanted.get(key).stream()
                    .map(id -> view(id, model.get(id), deviceValues.get(id))).toList();
            Presence p = online.get(key);
            items.add(new DeviceLatest(key, d.getName(), p != null && p.online(), views));
        }
        return new LatestBatchView(items, missing);
    }

    /**
     * 校验请求并合并重复的 deviceKey：返回按首次出现顺序的「Key → 属性（按出现顺序去重）」。
     * 条目数按请求原样计（合并前），属性数按单个条目计。
     */
    private static Map<String, Set<String>> validate(LatestBatchRequest request) {
        if (request == null || request.items() == null || request.items().isEmpty()) {
            throw invalid("items 不能为空");
        }
        if (request.items().size() > MAX_ITEMS) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "一次最多查询 " + MAX_ITEMS + " 项", "TOO_MANY_ITEMS");
        }
        Map<String, Set<String>> wanted = new LinkedHashMap<>();
        for (Item item : request.items()) {
            if (item == null || item.deviceKey() == null || item.deviceKey().isBlank()) {
                throw invalid("deviceKey 不能为空");
            }
            if (item.deviceKey().length() > MAX_DEVICE_KEY_LENGTH) {
                throw invalid("deviceKey 不能超过 " + MAX_DEVICE_KEY_LENGTH + " 个字符");
            }
            List<String> properties = item.properties();
            if (properties == null || properties.isEmpty()) {
                throw invalid("properties 不能为空");
            }
            if (properties.size() > MAX_PROPERTIES) {
                throw ApiException.legacy(HttpStatus.BAD_REQUEST, "每台设备最多查询 " + MAX_PROPERTIES + " 个属性",
                        "TOO_MANY_PROPERTIES");
            }
            for (String p : properties) {
                if (p == null || !IDENTIFIER.matcher(p).matches()) {
                    throw invalid("属性标识不合法");
                }
            }
            wanted.computeIfAbsent(item.deviceKey(), k -> new LinkedHashSet<>()).addAll(properties);
        }
        return wanted;
    }

    /** 查出设备所属产品的物模型：产品 id → 属性定义；产品没有物模型时为空 Map。 */
    private Map<Long, Map<String, PropertySpec>> models(List<Device> found) {
        Set<Long> productIds = found.stream().map(Device::getProductId).collect(Collectors.toSet());
        Map<Long, Map<String, PropertySpec>> models = new HashMap<>();
        for (Product p : products.selectBatchIds(productIds)) {
            models.put(p.getId(), thingModels.find(p.getProductKey()).map(ProductProfile::properties).orElse(Map.of()));
        }
        return models;
    }

    /**
     * 一个属性的视图：模型外的属性名称取标识本身、带 Redis 原值与时间、元数据（单位、小数位、类型、枚举文字）为 null；
     * 模型内的带元数据。无样本时值与时间为 null。
     */
    static ValueView view(String identifier, PropertySpec spec, LatestValue v) {
        Object value = v == null ? null : v.value();
        if (spec == null) {
            return new ValueView(identifier, identifier, value, v == null ? null : v.ts(), null, null, null, null);
        }
        return new ValueView(identifier, spec.name(), value, v == null ? null : v.ts(), spec.unit(), spec.decimals(),
                spec.dataType() == null ? null : spec.dataType().name(),
                value == null ? null : TelemetryController.enumLabel(spec, value));
    }

    private static ApiException invalid(String detail) {
        return ApiException.legacy(HttpStatus.BAD_REQUEST, detail, "INVALID_REQUEST");
    }
}
