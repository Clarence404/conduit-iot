package dev.conduit.server.shadow;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.device.Device;
import dev.conduit.server.device.DeviceMapper;
import dev.conduit.server.device.gateway.DownlinkRoute;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 流水线中的设备影子处理（V0.4-A2 spec 6.3、6.2 第 2、3 条）：设备经 {@code up/shadow} 的确认 / 拒绝与 {@code get}，
 * 以及设备上线后的补发。
 * <p><b>租户</b>：tenantId 一律由调用方取自身份缓存（可信），这里在该租户上下文中按 deviceKey 查设备，再按设备 id 读写影子；
 * 不采信报文内容中的任何租户或设备信息。
 * <p><b>错误</b>：{@link #handle} 的不合法内容抛 {@link DecodeException}（流水线进死信）；数据库 / Redis 等异常原样抛出，
 * 流水线按可恢复错误规则不 ACK、等认领重投。{@link #onConnected} 从不抛出：失败只记 WARN（每分钟最多一条，附被抑制的次数），
 * 不能拖住在线状态的处理与 ACK，由重发清扫与设备 {@code get} 兜底。
 * <p>日志不记期望值与设备上报的原因文本。
 */
@Component
public class ShadowUplinkHandler {

    private static final Logger log = LoggerFactory.getLogger(ShadowUplinkHandler.class);

    /** 上线触发失败 WARN 的最小间隔。 */
    static final Duration WARN_INTERVAL = Duration.ofMinutes(1);

    private final DeviceMapper devices;
    private final ShadowStore store;
    private final ShadowPublisher publisher;
    private final ThingModelCache thingModels;
    private final Clock clock;
    /** 上次记 WARN 的时刻（毫秒，0 表示从未）。 */
    private final AtomicLong lastWarnAt = new AtomicLong();
    /** 自上次 WARN 以来被抑制的失败次数。 */
    private final AtomicInteger suppressed = new AtomicInteger();

    public ShadowUplinkHandler(DeviceMapper devices, ShadowStore store, ShadowPublisher publisher,
                               ThingModelCache thingModels, Clock clock) {
        this.devices = devices;
        this.store = store;
        this.publisher = publisher;
        this.thingModels = thingModels;
        this.clock = clock;
    }

    /**
     * 处理一条设备影子报文。
     * <ul>
     *   <li>ack：确认的版本高于平台当前版本（无影子行时为 0）→ INVALID_SHADOW；code = 0 推进已确认版本，否则记录拒绝。
     *   旧版本晚到、重复的确认与拒绝不改字段（条件 UPDATE），视为已处理。</li>
     *   <li>get：下发当前文档，不受退避与确认 / 拒绝限制，但同一版本在 {@code conduit.shadow.get-min-interval}（默认 5 秒）内
     *   已下发给该设备时不再下发（节流，见 {@link ShadowPublisher.Mode#FORCE}）；设备从未设过期望值时，产品有可写属性才下发
     *   version 0 的空文档，不建行。</li>
     * </ul>
     *
     * @param tenantId   身份缓存给出的租户
     * @param productKey 身份缓存给出的产品 Key（下发 topic 用）
     * @param deviceKey  设备 Key
     * @return 是否为 {@code get} 且确实写入了下行流；被节流、无可下发内容或报文是 ack 时为 false
     *         （流水线据此决定是否跳过同批的上线补发：被节流的 get 不能顶替补发，上次下发可能已丢失）
     * @throws DecodeException UNKNOWN_DEVICE（该租户下没有此设备）或 INVALID_SHADOW（确认版本超前）
     * @throws RuntimeException 数据库或写下行流失败（可恢复，流水线不 ACK、等重投）
     */
    public boolean handle(long tenantId, String productKey, String deviceKey, ShadowMessage msg) {
        return handle(tenantId, productKey, deviceKey, msg, DownlinkRoute.DIRECT);
    }

    /**
     * 同 {@link #handle(long, String, String, ShadowMessage)}，另指定报文的来源（V0.4-D spec 8）：{@code get} 按来源回复——
     * 经网关 {@code up/sub/shadow} 来的经该网关的 {@code down/sub/shadow} 下发，直连的走直连 topic，不看在线状态。
     *
     * @param source 报文来源的路由：直连为 {@link DownlinkRoute#DIRECT}；经网关为该网关（productKey 取网关的可信身份）
     */
    public boolean handle(long tenantId, String productKey, String deviceKey, ShadowMessage msg,
                          DownlinkRoute source) {
        return TenantContext.callAs(tenantId, () -> {
            Device device = devices.selectOne(new LambdaQueryWrapper<Device>().eq(Device::getDeviceKey, deviceKey));
            if (device == null) {
                throw new DecodeException(DeadReason.UNKNOWN_DEVICE, deviceKey);
            }
            DeviceShadow shadow = store.find(device.getId()).orElse(null);
            Instant now = clock.instant();
            if (msg.method() == ShadowMessage.Method.GET) {
                DeviceShadow doc = shadow != null ? shadow : emptyShadow();
                boolean sent = publisher.publish(doc, productKey, deviceKey, model(productKey), now,
                        ShadowPublisher.Mode.FORCE, source);
                log.debug("Shadow get: deviceKey={} version={} sent={}", deviceKey, doc.getVersion(), sent);
                return sent;
            }
            long current = shadow == null || shadow.getVersion() == null ? 0 : shadow.getVersion();
            if (msg.version() > current) {
                throw new DecodeException(DeadReason.INVALID_SHADOW, "ack version above current version");
            }
            if (msg.accepted()) {
                boolean changed = store.applyAck(tenantId, device.getId(), msg.version(), now);
                log.debug("Shadow ack: deviceKey={} version={} changed={}", deviceKey, msg.version(), changed);
            } else if (store.applyReject(tenantId, device.getId(), msg.version(), msg.code(), msg.message(),
                    msg.property(), now)) {
                log.info("Shadow rejected by device: deviceKey={} version={} code={} property={}", deviceKey,
                        msg.version(), msg.code(), msg.property());
            } else {
                log.debug("Shadow reject ignored (stale or duplicate): deviceKey={} version={}", deviceKey,
                        msg.version());
            }
            return false;
        });
    }

    /**
     * 单台设备上线后的补发，见 {@link #onConnected(long, Map)}。
     */
    public void onConnected(long tenantId, String productKey, String deviceKey) {
        onConnected(tenantId, Map.of(deviceKey, productKey));
    }

    /**
     * 同一租户的一批设备上线后的补发（spec 6.2 第 2 条）：一次查询找出影子尚待确认、且当前版本未被拒绝的设备，
     * 逐台以 {@link ShadowPublisher.Mode#RECONNECT} 下发：不看退避（在线状态可能滞后，清扫刚发给「看似在线」设备的那次可能已丢失），
     * 但比较读到的 last_sent_at，读行之后别的实例已下发则不重复。
     * 从不抛出：任何失败只记 WARN（限频），不影响其余设备。
     *
     * @param tenantId           身份缓存给出的租户
     * @param productKeyByDevice 设备 Key → 产品 Key
     */
    public void onConnected(long tenantId, Map<String, String> productKeyByDevice) {
        if (productKeyByDevice.isEmpty()) {
            return;
        }
        try {
            TenantContext.runAs(tenantId, () -> {
                for (DeviceShadowMapper.UnackedDevice pending : store.findUnacked(productKeyByDevice.keySet())) {
                    publishOnConnect(pending, productKeyByDevice.get(pending.deviceKey()));
                }
            });
        } catch (RuntimeException e) {
            warnLimited(productKeyByDevice.size(), e);
        }
    }

    /** 上线补发一台设备；失败只记 WARN（限频）。须在设备租户上下文中调用。 */
    private void publishOnConnect(DeviceShadowMapper.UnackedDevice pending, String productKey) {
        try {
            DeviceShadow shadow = store.find(pending.deviceId()).orElse(null);
            if (shadow == null) {
                return;
            }
            boolean sent = publisher.publish(shadow, productKey, pending.deviceKey(), model(productKey),
                    clock.instant(), ShadowPublisher.Mode.RECONNECT);
            log.debug("Shadow on connect: deviceKey={} version={} sent={}", pending.deviceKey(), shadow.getVersion(),
                    sent);
        } catch (RuntimeException e) {
            warnLimited(1, e);
        }
    }

    /** 上线补发失败的 WARN：每 {@link #WARN_INTERVAL} 最多一条，附期间被抑制的次数；其余降为 DEBUG。 */
    private void warnLimited(int devicesAffected, RuntimeException e) {
        long now = clock.millis();
        long last = lastWarnAt.get();
        if ((last == 0 || now - last >= WARN_INTERVAL.toMillis()) && lastWarnAt.compareAndSet(last, now)) {
            log.warn("Shadow publish on connect failed for {} device(s), sweeper or device get will resend "
                    + "(suppressed {} earlier failure(s)): {}", devicesAffected, suppressed.getAndSet(0), e.toString());
        } else {
            suppressed.incrementAndGet();
            log.debug("Shadow publish on connect failed for {} device(s): {}", devicesAffected, e.toString());
        }
    }

    /** 产品当前物模型属性；产品不存在时为空（下发的文档 desired 为空）。 */
    private Map<String, PropertySpec> model(String productKey) {
        return thingModels.find(productKey).map(ProductProfile::properties).orElse(Map.of());
    }

    /** 从未设过期望值的设备：version 0 的临时影子（不入库），下发空文档。 */
    private static DeviceShadow emptyShadow() {
        DeviceShadow empty = new DeviceShadow();
        empty.setVersion(0L);
        return empty;
    }
}
