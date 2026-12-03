package dev.conduit.server.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.auth.AuthPrincipal;
import dev.conduit.server.authorization.AuthorizationContext;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceService;
import dev.conduit.server.organization.Site;
import dev.conduit.server.organization.SiteMapper;
import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.shadow.ShadowDtos.PatchDesiredRequest;
import dev.conduit.server.shadow.ShadowDtos.ShadowDispatch;
import dev.conduit.server.shadow.ShadowDtos.ShadowView;
import dev.conduit.server.telemetry.LatestValue;
import dev.conduit.server.telemetry.LatestValueStore;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import dev.conduit.server.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 设备影子的查询、修改期望值与重新下发（V0.4-A2 spec 6.1）。
 * <p>设备一律经 {@link DeviceService#require} 取得（租户与项目 / 站点范围过滤，范围外 404），再按 device_id 读写影子；
 * 访问 Redis（在线、最新值）只用查出的 deviceKey。
 * <p>事务与下发：期望值在 {@link TransactionTemplate} 事务内锁影子行修改，{@code execute} 正常返回即已提交，之后才下发
 * （与 A1 {@code CommandService} 相同的理由：不用 {@code afterCommit} 回调，写流结果才能如实反映在响应里；
 * 回滚或提交失败时不会下发）。下发不持有事务；写流失败仍返回 200，{@code dispatch = RETRY_PENDING}，记 WARN，由重发清扫补发。
 * <p>日志：每次修改 / 重新下发记一行 INFO（设备、属性标识、新版本、操作人），<b>不记期望值</b>。
 */
@Service
public class ShadowService {

    private static final Logger log = LoggerFactory.getLogger(ShadowService.class);

    /** 单次修改最多的属性数。 */
    static final int MAX_CHANGES = 32;
    /** 文档最多的属性数。 */
    static final int MAX_PROPERTIES = 64;
    /** 文档序列化后的最大字节数。 */
    static final int MAX_DOCUMENT_BYTES = 16 * 1024;
    /** 与 GET /devices/{deviceKey}/latest 相同的权限码。 */
    static final String LATEST_PERMISSION = "telemetry.latest.read";

    private final DeviceService devices;
    private final ProductMapper products;
    private final SiteMapper sites;
    private final ThingModelCache thingModels;
    private final ShadowStore store;
    private final ShadowPublisher publisher;
    private final PresenceStore presence;
    private final LatestValueStore latest;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    public ShadowService(DeviceService devices, ProductMapper products, SiteMapper sites, ThingModelCache thingModels,
                         ShadowStore store, ShadowPublisher publisher, PresenceStore presence, LatestValueStore latest,
                         TransactionTemplate tx, ObjectMapper json, Clock clock) {
        this.devices = devices;
        this.products = products;
        this.sites = sites;
        this.thingModels = thingModels;
        this.store = store;
        this.publisher = publisher;
        this.presence = presence;
        this.latest = latest;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
    }

    /**
     * 读设备影子。设备无影子行时返回 version 0 的空影子。上报值、上报时间与同步状态需要读最新值权限
     * （与 {@code GET …/latest} 相同），没有时这些字段为 null。
     */
    public ShadowView view(String deviceKey) {
        Device device = devices.require(deviceKey);
        Map<String, PropertySpec> model = model(productKey(device));
        boolean online = online(device.getDeviceKey());
        Map<String, LatestValue> values = canReadLatest(device) ? latest.get(device.getDeviceKey()) : null;
        return ShadowSync.evaluate(store.find(device.getId()).orElse(null), model, values, online);
    }

    /**
     * 修改期望值（PATCH）。
     * <p>校验顺序（任一步失败都不改数据）：设备范围 404 → 停用 409 DEVICE_DISABLED → 请求格式 / 属性数 400 →
     * 属性不存在或不可写 400 PROPERTY_NOT_WRITABLE（值为 null 的清除不检查，已不可写或已删除的属性也能清除）→
     * 值不合格 400 → 版本冲突 409 SHADOW_VERSION_CONFLICT → 文档超过 64 个属性或 16 KiB 400 SHADOW_TOO_LARGE。
     * <p>与当前期望值完全相同（值相同、清除不存在的项）不加版本、不下发，{@code dispatch = UNCHANGED}。
     *
     * @param actor   操作人；用户名作为 updatedBy 快照并写入日志
     * @param request {@code desired} 为属性标识 → 值（null 清除），{@code expectedVersion} 可选
     * @return 修改后的影子与下发结果
     */
    public ShadowView patchDesired(AuthPrincipal actor, String deviceKey, PatchDesiredRequest request) {
        Device device = devices.require(deviceKey);
        requireEnabled(device);
        JsonNode body = request == null ? null : request.desired();
        if (body == null || !body.isObject() || body.isEmpty()) {
            throw ApiException.badRequest("desired 必须是非空的 JSON 对象");
        }
        if (body.size() > MAX_CHANGES) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "单次最多修改 " + MAX_CHANGES + " 个属性", "TOO_MANY_PROPERTIES");
        }
        String productKey = productKey(device);
        Map<String, PropertySpec> model = model(productKey);
        Map<String, JsonNode> changes = validate(body, model);
        Long expected = request.expectedVersion();

        // 无影子行且全是清除：什么也不用做，不建行（没有设过期望值的设备没有行）
        Optional<DeviceShadow> existing = store.find(device.getId());
        if (existing.isEmpty() && changes.values().stream().allMatch(v -> v == null)) {
            checkVersion(expected, 0);
            return respond(device, model, ShadowDispatch.UNCHANGED);
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        List<String> changed = new ArrayList<>();
        DeviceShadow saved = tx.execute(status -> {
            DeviceShadow locked = store.lockOrCreate(device.getTenantId(), device.getId());
            long current = locked.getVersion() == null ? 0 : locked.getVersion();
            checkVersion(expected, current);
            long next = current + 1;
            Map<String, DesiredEntry> merged = locked.getDesired() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(locked.getDesired());
            changes.forEach((id, value) -> {
                if (value == null) {
                    if (merged.remove(id) != null) {
                        changed.add(id);
                    }
                    return;
                }
                DesiredEntry old = merged.get(id);
                if (old == null || !sameValue(old.value(), value)) {
                    merged.put(id, new DesiredEntry(value, now.toEpochMilli(), actor.username(), next));
                    changed.add(id);
                }
            });
            if (changed.isEmpty()) {
                return null;
            }
            checkSize(merged);
            store.saveDesired(device.getId(), merged, next);
            locked.setDesired(merged);
            locked.setVersion(next);
            return locked;
        });
        if (saved == null) {
            return respond(device, model, ShadowDispatch.UNCHANGED);
        }
        log.info("Shadow desired updated: deviceKey={} properties={} version={} user={}", device.getDeviceKey(),
                changed, saved.getVersion(), actor.username());
        return respond(device, model, dispatch(saved, productKey, device.getDeviceKey(), model, now));
    }

    /**
     * 重新下发（POST resync）：期望值内容不变、版本 +1，设备在线则立即下发。各期望项的版本改为新版本（修改时间与人不变），
     * 因而在设备确认前显示「待同步」。用于确认后实际值又偏离期望值、或设备丢失状态时让设备重新应用。
     * <p>设备范围 404 → 停用 409 DEVICE_DISABLED → 无影子、期望值为空，或期望项全部已不可写 / 已从物模型删除（下发的文档里
     * 一个属性都没有）409 SHADOW_EMPTY。
     */
    public ShadowView resync(AuthPrincipal actor, String deviceKey) {
        Device device = devices.require(deviceKey);
        requireEnabled(device);
        String productKey = productKey(device);
        Map<String, PropertySpec> model = model(productKey);
        if (!store.find(device.getId()).map(s -> hasSendable(s, model)).orElse(false)) {
            throw emptyShadow();
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        DeviceShadow saved = tx.execute(status -> {
            DeviceShadow locked = store.lockOrCreate(device.getTenantId(), device.getId());
            if (!hasSendable(locked, model)) {
                throw emptyShadow();
            }
            long next = (locked.getVersion() == null ? 0 : locked.getVersion()) + 1;
            Map<String, DesiredEntry> rebased = new LinkedHashMap<>();
            locked.getDesired().forEach((id, e) ->
                    rebased.put(id, new DesiredEntry(e.value(), e.updatedAt(), e.updatedBy(), next)));
            store.saveDesired(device.getId(), rebased, next);
            locked.setDesired(rebased);
            locked.setVersion(next);
            return locked;
        });
        log.info("Shadow resync: deviceKey={} properties={} version={} user={}", device.getDeviceKey(),
                saved.getDesired().keySet(), saved.getVersion(), actor.username());
        return respond(device, model, dispatch(saved, productKey, device.getDeviceKey(), model, now));
    }

    /**
     * 提交后下发：设备离线只保存；在线则经 {@link ShadowPublisher}（非强制，新版本总能认领）下发。
     * 读在线状态或写下行流失败都不影响已提交的修改：记 WARN，返回 RETRY_PENDING。
     */
    private ShadowDispatch dispatch(DeviceShadow saved, String productKey, String deviceKey,
                                    Map<String, PropertySpec> model, Instant now) {
        try {
            if (!online(deviceKey)) {
                return ShadowDispatch.DEVICE_OFFLINE;
            }
            return publisher.publish(saved, productKey, deviceKey, model, now, false)
                    ? ShadowDispatch.SENT : ShadowDispatch.SUPERSEDED;
        } catch (RuntimeException e) {
            log.warn("Shadow dispatch failed, sweeper will resend: deviceKey={} version={}", deviceKey,
                    saved.getVersion(), e);
            return ShadowDispatch.RETRY_PENDING;
        }
    }

    /** 写操作之后的响应：重新读影子；读 Redis 失败时降级（视为离线 / 不显示上报值），不让已提交的修改报错。 */
    private ShadowView respond(Device device, Map<String, PropertySpec> model, ShadowDispatch dispatch) {
        boolean online;
        Map<String, LatestValue> values;
        try {
            online = online(device.getDeviceKey());
            values = canReadLatest(device) ? latest.get(device.getDeviceKey()) : null;
        } catch (RuntimeException e) {
            log.warn("Shadow view degraded, Redis unavailable: deviceKey={}", device.getDeviceKey(), e);
            online = false;
            values = null;
        }
        return ShadowSync.evaluate(store.find(device.getId()).orElse(null), model, values, online)
                .withDispatch(dispatch);
    }

    /**
     * 校验请求中的每个属性：先检查不存在或不可写（清除除外），再校验值；规范化后的值按请求顺序返回，清除为 null。
     */
    private Map<String, JsonNode> validate(JsonNode body, Map<String, PropertySpec> model) {
        Map<String, JsonNode> raw = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = body.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            raw.put(e.getKey(), e.getValue());
        }
        List<String> notWritable = new ArrayList<>();
        raw.forEach((id, v) -> {
            PropertySpec spec = model.get(id);
            if (v != null && !v.isNull() && (spec == null || !spec.writable())) {
                notWritable.add(id);
            }
        });
        if (!notWritable.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "属性不存在或不可写: " + String.join(", ", notWritable),
                    "PROPERTY_NOT_WRITABLE");
        }
        List<String> errors = new ArrayList<>();
        Map<String, JsonNode> out = new LinkedHashMap<>();
        raw.forEach((id, v) -> {
            if (v == null || v.isNull()) {
                out.put(id, null);
                return;
            }
            JsonNode normalized = DesiredValueValidator.validate(model.get(id), v, errors);
            if (normalized != null) {
                out.put(id, normalized);
            }
        });
        if (!errors.isEmpty()) {
            throw ApiException.badRequest(String.join("；", errors));
        }
        return out;
    }

    /** 文档最多 64 个属性，序列化后不超过 16 KiB；超出 400 SHADOW_TOO_LARGE。 */
    private void checkSize(Map<String, DesiredEntry> merged) {
        if (merged.size() > MAX_PROPERTIES) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "期望值最多 " + MAX_PROPERTIES + " 个属性", "SHADOW_TOO_LARGE");
        }
        int bytes;
        try {
            bytes = json.writeValueAsString(merged).getBytes(StandardCharsets.UTF_8).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize desired document", e);
        }
        if (bytes > MAX_DOCUMENT_BYTES) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "期望值文档不能超过 16 KiB", "SHADOW_TOO_LARGE");
        }
    }

    private static void checkVersion(Long expected, long current) {
        if (expected != null && expected != current) {
            throw new ApiException(HttpStatus.CONFLICT, "影子已被他人修改（当前版本 " + current + "）",
                    "SHADOW_VERSION_CONFLICT");
        }
    }

    private static void requireEnabled(Device device) {
        if (!Device.ENABLED.equals(device.getStatus())) {
            throw new ApiException(HttpStatus.CONFLICT, "设备已停用，不能修改期望值", "DEVICE_DISABLED");
        }
    }

    /** 影子中是否至少有一项会进入下发文档：属性仍在物模型中且可写、期望值非空（与 ShadowPublisher 的过滤一致）。 */
    private static boolean hasSendable(DeviceShadow shadow, Map<String, PropertySpec> model) {
        if (shadow.getDesired() == null) {
            return false;
        }
        return shadow.getDesired().entrySet().stream().anyMatch(e -> {
            PropertySpec spec = model.get(e.getKey());
            return spec != null && spec.writable() && e.getValue().value() != null && !e.getValue().value().isNull();
        });
    }

    private static ApiException emptyShadow() {
        return new ApiException(HttpStatus.CONFLICT, "设备没有可下发的期望值（无期望值，或期望的属性均已不可写或已删除），无需重新下发", "SHADOW_EMPTY");
    }

    /** 同一值：数值按数值比较（库中读回的 IntNode 与新值 LongNode 视为相等），其余按 JSON 相等。 */
    static boolean sameValue(JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.isNumber() && b.isNumber()) {
            return a.decimalValue().compareTo(b.decimalValue()) == 0;
        }
        return a.equals(b);
    }

    /**
     * 当前用户能否读该设备的最新值。shadow 授权模式（未设置请求范围）沿用旧路径矩阵：租户成员都能读最新值；
     * enforce / read-only 模式下须在设备所在项目 / 站点（或租户级）持有 {@code telemetry.latest.read}。
     */
    private boolean canReadLatest(Device device) {
        if (AuthorizationContext.current() == null) {
            return true;
        }
        Site site = sites.selectById(device.getSiteId());
        Set<String> granted = AuthorizationContext.permissions(site == null ? null : site.getProjectId(),
                device.getSiteId());
        return granted != null && granted.contains(LATEST_PERMISSION);
    }

    private boolean online(String deviceKey) {
        return presence.get(deviceKey).map(Presence::online).orElse(false);
    }

    private Map<String, PropertySpec> model(String productKey) {
        return thingModels.find(productKey).map(ProductProfile::properties).orElse(Map.of());
    }

    private String productKey(Device device) {
        Product product = products.selectById(device.getProductId());
        if (product == null) {
            throw ApiException.notFound("产品不存在");
        }
        return product.getProductKey();
    }
}
