package dev.conduit.server.device.gateway;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.PublishResult;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.server.pipeline.GatewayBinding;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.GatewayChildrenMapper;
import dev.conduit.server.tenant.system.GatewayChildrenMapper.GatewayChild;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 网关掉线级联与解绑下线（V0.4-D spec 7）：为子设备写出来源为某网关的 {@code PRESENCE_DISCONNECTED}，经
 * {@link MessageBus#publish(List)} 按布局写入子设备所在的上行流，由流水线与规则运行时照常处理。
 *
 * <p>写出的消息：deviceKey = 子设备、payload 为空、属性 {@code gateway={gwDk}} 与 {@code source=cascade|unbind}。
 * 流水线对经网关的下线不做绑定校验，只在当前在线来源为 {@code gateway:{gwDk}} 时生效（{@code since} 守护），因此
 * <b>不预先读在线状态过滤</b>，网关的全部子设备都写一条：直连在线或经别处在线的子设备自然忽略它；而按读到的在线状态过滤
 * 会漏掉「login 已在流里、尚未处理」的子设备（login 之后被处理就会停在在线），写给全部子设备则由 since 正确排序。
 *
 * <ul>
 *   <li><b>级联</b>（{@link #cascade}）：流水线处理直连 EMQX 断开事件时，先用 {@link #gateways} 经 {@link GatewayKeyRegistry}
 *       （Redis，不查库）筛出网关，只对网关调用。<b>不要求断开事件生效</b>：网关重连之后才处理到的断开（含写出失败后的重投）
 *       照样级联——重新 login 的子设备 since 更晚、拒绝迟到的级联，没有重新 login 的本来就该离线；只看生效会让它们停在在线。
 *       时间 = 网关断开事件时间（EMQX 时钟），productKey = 子设备产品。网关快速重连后子设备的 login（接收时间更晚）
 *       先被处理时，迟到的级联因 since 更早被拒。</li>
 *   <li><b>解绑</b>（{@link #onUnbound}）：显式解绑、删除网关或停用 / 退役网关（终审 I2，绑定保留）提交后，为本次解除的子设备写来源为旧网关的下线（一次 publish）；时间 = server 当前时间，
 *       尽力而为（失败只记 WARN，子设备可能停在「经旧网关在线」直到下一次上下线或数据事件）。</li>
 * </ul>
 */
@Component
public class GatewayPresenceCascade {

    private static final Logger log = LoggerFactory.getLogger(GatewayPresenceCascade.class);

    /** 级联下线消息的 source 属性名。 */
    public static final String ATTR_SOURCE = GatewayBinding.ATTR_SOURCE;
    /** source：网关掉线级联。 */
    public static final String SOURCE_CASCADE = GatewayBinding.SOURCE_CASCADE;
    /** source：解绑 / 删除网关。 */
    public static final String SOURCE_UNBIND = GatewayBinding.SOURCE_UNBIND;

    /** 跨租户查询子设备时一次 IN 的网关 Key 数。 */
    private static final int QUERY_CHUNK = 1000;
    /** 一次 publish 的消息数（每台网关最多 200 台子设备，一批断开事件可能涉及很多网关）。 */
    private static final int PUBLISH_CHUNK = 1000;

    /**
     * 一次网关的 EMQX 断开事件。
     *
     * @param gatewayKey 断开的网关 Key（经 {@link #gateways} 筛出；已没有子设备时无事可做）
     * @param eventTime  断开事件时间（毫秒，EMQX 时钟），即写出的下线消息的 receivedAt
     */
    public record Disconnect(String gatewayKey, long eventTime) {
    }

    private final MessageBus bus;
    private final GatewayChildrenMapper children;
    private final GatewayKeyRegistry registry;
    private final Clock clock;

    public GatewayPresenceCascade(MessageBus bus, GatewayChildrenMapper children, GatewayKeyRegistry registry,
                                  Clock clock) {
        this.bus = bus;
        this.children = children;
        this.registry = registry;
        this.clock = clock;
    }

    /**
     * 从断开的直连设备 Key 中筛出网关（一次 Redis {@code SMISMEMBER}，不查库）；筛不出的断开调用方直接确认。
     *
     * @throws RuntimeException Redis 异常原样抛出（可恢复，由调用方退避）
     */
    public Set<String> gateways(Collection<String> deviceKeys) {
        return registry.members(deviceKeys);
    }

    /**
     * 记下本批经绑定校验确认的网关 Key（流水线在写子设备在线状态的同一批内调用），使它们之后的断开会级联。
     *
     * @throws RuntimeException Redis 异常原样抛出（可恢复，由调用方退避）
     */
    public void registerGateways(Collection<String> gatewayKeys) {
        registry.addAll(gatewayKeys);
    }

    /**
     * 为一批网关的断开事件级联子设备下线。一次跨租户查询（{@code callAsSystem("gateway-cascade")}，每次调用一行 INFO；
     * 流水线只在本批确有网关断开时调用）取出子设备，每个事件 × 每台子设备一条消息，分块 publish。
     * 同一网关在一批里断开多次时每个事件各级联一次（时间不同，由 since 排序）。
     *
     * @return 至少一条下线未能写出的网关 Key（调用方不确认这些断开事件，重投时再次级联；重复的下线是空操作）
     * @throws RuntimeException 子设备查询失败（PostgreSQL 不可用等），原样抛出由调用方按可恢复性处理
     */
    public Set<String> cascade(Collection<Disconnect> disconnects) {
        if (disconnects.isEmpty()) {
            return Set.of();
        }
        Set<String> keys = new LinkedHashSet<>();
        disconnects.forEach(d -> keys.add(d.gatewayKey()));
        Map<String, List<GatewayChild>> byGateway = TenantContext.callAsSystem("gateway-cascade", () -> {
            Map<String, List<GatewayChild>> found = new LinkedHashMap<>();
            List<String> all = List.copyOf(keys);
            for (int i = 0; i < all.size(); i += QUERY_CHUNK) {
                for (GatewayChild c : children.findChildren(all.subList(i, Math.min(all.size(), i + QUERY_CHUNK)))) {
                    found.computeIfAbsent(c.gatewayKey(), k -> new ArrayList<>()).add(c);
                }
            }
            return found;
        });
        if (byGateway.isEmpty()) {
            return Set.of();
        }
        List<RawMessage> messages = new ArrayList<>();
        List<String> owners = new ArrayList<>();
        for (Disconnect d : disconnects) {
            for (GatewayChild c : byGateway.getOrDefault(d.gatewayKey(), List.of())) {
                messages.add(disconnect(c.productKey(), c.childKey(), d.gatewayKey(), d.eventTime(), SOURCE_CASCADE));
                owners.add(d.gatewayKey());
            }
        }
        Set<String> failed = publish(messages, owners);
        if (!failed.isEmpty()) {
            log.warn("Gateway offline cascade partially failed, disconnect events left for redelivery: gateways={}, failed={}",
                    byGateway.size(), failed.size());
        }
        log.debug("Gateway offline cascade: gateways={} children={} failedGateways={}", byGateway.size(),
                messages.size(), failed.size());
        return failed;
    }

    /**
     * 一次解绑请求或删除网关提交后，为本次解除的全部子设备写来源为旧网关的下线（spec 7，一次 publish），使它们不停留在
     * 「经旧网关在线」；删除网关时另把网关 Key 移出 {@link GatewayKeyRegistry}。
     * 事件在提交后同步发布，这里抛出会让已提交的请求返回 500，因此任何失败只记 WARN、不抛出。
     */
    @EventListener
    public void onUnbound(SubDeviceUnboundEvent event) {
        long now = clock.millis();
        List<RawMessage> messages = event.childKeys().stream()
                .map(child -> disconnect(null, child, event.oldGatewayKey(), now, SOURCE_UNBIND)).toList();
        try {
            List<PublishResult> results = bus.publish(messages);
            long failed = messages.size() - results.stream().filter(PublishResult::succeeded).count();
            if (failed > 0) {
                log.warn("Failed to publish {} of {} unbind disconnect(s), those sub-devices may stay online via old "
                        + "gateway until their next presence event: gateway={}", failed, messages.size(),
                        event.oldGatewayKey());
            }
        } catch (RuntimeException e) {
            log.warn("Failed to publish {} unbind disconnect(s), sub-devices may stay online via old gateway until their "
                    + "next presence event: gateway={}: {}", messages.size(), event.oldGatewayKey(), e.toString());
        }
        if (event.gatewayDeleted()) {
            try {
                registry.remove(event.oldGatewayKey());
            } catch (RuntimeException e) {
                log.warn("Failed to remove deleted gateway from gateway key set (harmless, costs one lookup per "
                        + "disconnect of a device reusing the key): gateway={}: {}", event.oldGatewayKey(), e.toString());
            }
        }
    }

    /** 分块发布，返回有任一条失败（含整块抛出）的网关 Key；owners 与 messages 等长同序。 */
    private Set<String> publish(List<RawMessage> messages, List<String> owners) {
        Set<String> failed = new LinkedHashSet<>();
        for (int i = 0; i < messages.size(); i += PUBLISH_CHUNK) {
            int end = Math.min(messages.size(), i + PUBLISH_CHUNK);
            List<PublishResult> results;
            try {
                results = bus.publish(messages.subList(i, end));
            } catch (RuntimeException e) {
                log.debug("Gateway cascade publish failed: {}", e.toString());
                failed.addAll(owners.subList(i, end));
                continue;
            }
            for (int j = i; j < end; j++) {
                int r = j - i;
                if (r >= results.size() || !results.get(r).succeeded()) {
                    failed.add(owners.get(j));
                }
            }
        }
        return failed;
    }

    /** 构造一条来源为网关的子设备下线消息（payload 为空，流水线取 receivedAt 为事件时间）。 */
    private static RawMessage disconnect(String productKey, String childKey, String gatewayKey, long at, String source) {
        return new RawMessage(productKey, childKey, MessageType.PRESENCE_DISCONNECTED, new byte[0], at,
                Map.of(GatewayBinding.ATTR_GATEWAY, gatewayKey, ATTR_SOURCE, source));
    }
}
