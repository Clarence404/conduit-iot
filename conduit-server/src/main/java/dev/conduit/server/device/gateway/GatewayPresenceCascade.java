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
 *   <li><b>级联</b>（{@link #cascade}）：流水线处理网关自己的 EMQX 断开事件、且该事件真正生效时调用；
 *       时间 = 网关断开事件时间（EMQX 时钟），productKey = 子设备产品。网关快速重连后子设备的 login（接收时间更晚）
 *       先被处理时，迟到的级联因 since 更早被拒。</li>
 *   <li><b>解绑</b>（{@link #onUnbound}）：显式解绑或删除网关提交后，为子设备写一条来源为旧网关的下线；时间 = server 当前时间，
 *       尽力而为（失败只记 WARN，子设备可能停在「经旧网关在线」直到下一次上下线或数据事件）。</li>
 * </ul>
 */
@Component
public class GatewayPresenceCascade {

    private static final Logger log = LoggerFactory.getLogger(GatewayPresenceCascade.class);

    /** 级联下线消息的 source 属性名。 */
    public static final String ATTR_SOURCE = "source";
    /** source：网关掉线级联。 */
    public static final String SOURCE_CASCADE = "cascade";
    /** source：解绑 / 删除网关。 */
    public static final String SOURCE_UNBIND = "unbind";

    /** 跨租户查询子设备时一次 IN 的网关 Key 数。 */
    private static final int QUERY_CHUNK = 1000;
    /** 一次 publish 的消息数（每台网关最多 200 台子设备，一批断开事件可能涉及很多网关）。 */
    private static final int PUBLISH_CHUNK = 1000;

    /**
     * 一次生效的网关（候选）断开事件。
     *
     * @param gatewayKey 断开的设备 Key（不一定是网关：流水线不知道，查不到子设备即无事可做）
     * @param eventTime  断开事件时间（毫秒，EMQX 时钟），即写出的下线消息的 receivedAt
     */
    public record Disconnect(String gatewayKey, long eventTime) {
    }

    private final MessageBus bus;
    private final GatewayChildrenMapper children;
    private final Clock clock;

    public GatewayPresenceCascade(MessageBus bus, GatewayChildrenMapper children, Clock clock) {
        this.bus = bus;
        this.children = children;
        this.clock = clock;
    }

    /**
     * 为一批生效的直连断开事件级联子设备下线。一次跨租户查询（{@code callAsSystem("gateway-cascade")}，每次调用一行 INFO；
     * 流水线只在本批有生效的直连断开时调用）取出其中网关的子设备，每个事件 × 每台子设备一条消息，分块 publish。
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
     * 子设备解绑（显式解绑或删除网关）提交后，为它写一条来源为旧网关的下线（spec 7），使它不停留在「经旧网关在线」。
     * 事件在提交后同步发布，这里抛出会让已提交的请求返回 500，因此任何失败只记 WARN、不抛出。
     */
    @EventListener
    public void onUnbound(SubDeviceUnboundEvent event) {
        try {
            RawMessage message = disconnect(null, event.childKey(), event.oldGatewayKey(), clock.millis(),
                    SOURCE_UNBIND);
            PublishResult result = bus.publish(List.of(message)).getFirst();
            if (!result.succeeded()) {
                throw result.failure();
            }
        } catch (RuntimeException e) {
            log.warn("Failed to publish unbind disconnect, sub-device may stay online via old gateway until its next "
                    + "presence event: deviceKey={}, gateway={}: {}", event.childKey(), event.oldGatewayKey(), e.toString());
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
