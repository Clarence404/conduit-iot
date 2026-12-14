package dev.conduit.server.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.command.CommandIds;
import dev.conduit.server.device.gateway.DownlinkRoute;
import dev.conduit.server.device.gateway.DownlinkRouter;
import dev.conduit.server.thingmodel.PropertySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

/**
 * 影子下发（V0.4-A2 spec 6.2）：先以条件 UPDATE（{@link ShadowStore#markSent}）认领本次下发，再把完整期望值文档
 * 写入下行流 {@code conduit:stream:down}（条目种类 SHADOW，topic {@code down/shadow}，过期 = 下发时刻 + 60 秒）。
 * <p><b>调用约定</b>：
 * <ul>
 *   <li>必须在设备所属租户的上下文中调用（markSent 受租户拦截器过滤）；流水线 / 清扫须先 {@code TenantContext.callAs}。</li>
 *   <li>不得在数据库事务内调用：认领是一条自动提交的 UPDATE，写 Redis 时不持有事务与行锁。</li>
 *   <li>写下行流的异常原样抛出；此时认领已生效（last_sent_at 已更新），由重发清扫在退避到期后补发。</li>
 * </ul>
 * <p>三种模式（{@link Mode}）：
 * <ul>
 *   <li>{@link Mode#RESEND}（修改 / 重新下发后、重发清扫；即 {@code force = false}）：已确认当前版本、或设备已拒绝当前版本时不下发；
 *   当前版本从未下发过则认领（修改 / 重新下发产生新版本走这里）；同一版本须距上次下发超过退避（{@link ShadowProperties#backoff}，
 *   与 {@code ShadowSweepMapper.findDue} 一致）。</li>
 *   <li>{@link Mode#RECONNECT}（上线触发，spec 6.2 第 2 条）：跳过条件同 RESEND，但<b>不看退避</b>——在线状态可能滞后，
 *   清扫可能刚对「看似在线」的设备发过一次而丢失，设备真正重连时不能再等最长 10 分钟。</li>
 *   <li>{@link Mode#FORCE}（设备 {@code get}；即 {@code force = true}）：不受退避与确认 / 拒绝限制，但按设备节流——
 *   以 {@code now − get-min-interval} 为阈值认领（{@link ShadowProperties#getMinInterval}，默认 5 秒）：同一版本在这段时间内
 *   已下发给该设备（任何途径）时认领失败、不下发，防止设备反复 get 放大成下行流量；认领同样比较版本，版本刚变时也不下发。
 *   有影子行才认领；无影子行（从未设过期望值）时，产品至少有一个可写属性才下发 version 0、desired 为空对象的文档（不建行、不记录），
 *   否则什么也不发。</li>
 * </ul>
 * <p><b>路由</b>（V0.4-D spec 8）：RESEND 与 RECONNECT 认领成功后按设备当前在线状态的来源选路由（{@link DownlinkRouter#current}，
 * 多一次 Redis 读）——经网关在线时条目带网关的完整 topic {@code down/sub/shadow}、文档末尾加子设备 {@code deviceKey}；
 * FORCE 不看在线状态，按 {@code get} 的来源回复（调用方传入，经网关的 get 经该网关回复）。直连时条目与文档与之前逐字节相同。
 * 读在线状态失败按写下行流失败处理（认领已生效，由清扫补发）。
 * <p>RESEND 与 RECONNECT 的认领都比较读到的 last_sent_at（乐观并发）：若读行之后别的实例（清扫、另一个上线事件、修改）已下发，
 * 认领失败、不重复下发；多个实例对同一行同时调用只有一个成功，即使各自的 now 略有先后。
 */
@Component
public class ShadowPublisher {

    private static final Logger log = LoggerFactory.getLogger(ShadowPublisher.class);

    /** 下行 topic 后缀，transport 拼为 {@code conduit/{pk}/{dk}/down/shadow}。 */
    static final String SHADOW_TOPIC = "down/shadow";
    /** 下行条目 id 前缀（只作条目标识，不入指令表）。 */
    static final String ID_PREFIX = "s-";
    /** 下行条目的过期时长（只用于 MQTT 消息过期与 transport 跳过过期条目；影子本身不过期）。 */
    static final Duration ENTRY_TTL = Duration.ofSeconds(60);
    /** 时间戳在 PostgreSQL 中的精度（微秒）：「不晚于观察值」的阈值取观察值 + 1 微秒。 */
    private static final Duration DB_TICK = Duration.ofNanos(1_000);

    private final ShadowStore store;
    private final DownlinkBus downlink;
    private final ObjectMapper json;
    private final ShadowProperties props;
    private final DownlinkRouter router;

    public ShadowPublisher(ShadowStore store, DownlinkBus downlink, ObjectMapper json, ShadowProperties props,
                           DownlinkRouter router) {
        this.store = store;
        this.downlink = downlink;
        this.json = json;
        this.props = props;
        this.router = router;
    }

    /** 下发模式，见类注释。 */
    public enum Mode {
        /** 修改 / 重新下发后与重发清扫：受退避约束。 */
        RESEND,
        /** 上线触发：不看退避，仍比较读到的 last_sent_at。 */
        RECONNECT,
        /** 设备 get：总是下发。 */
        FORCE
    }

    /**
     * 布尔版本：{@code force = true} 为 {@link Mode#FORCE}，否则 {@link Mode#RESEND}。
     */
    public boolean publish(DeviceShadow shadow, String productKey, String deviceKey, Map<String, PropertySpec> model,
                           Instant now, boolean force) {
        return publish(shadow, productKey, deviceKey, model, now, force ? Mode.FORCE : Mode.RESEND);
    }

    /**
     * 认领并下发设备的当前期望值文档。下发前按当前物模型去掉已删除或不可写的属性。
     *
     * @param shadow     影子行（由调用方刚读出或刚保存；可为 version 0 的临时对象）
     * @param productKey 产品 Key
     * @param deviceKey  设备 Key
     * @param model      产品当前物模型属性
     * @param now        下发时刻（报文 ts、认领时间与条目过期的基准）
     * @param mode       见类注释
     * @return 是否写入了下行流；false 表示按规则不需下发、被节流（FORCE）或已被别的实例认领
     * @throws RuntimeException 写下行流失败（结果未知）
     */
    public boolean publish(DeviceShadow shadow, String productKey, String deviceKey, Map<String, PropertySpec> model,
                           Instant now, Mode mode) {
        return publish(shadow, productKey, deviceKey, model, now, mode, DownlinkRoute.DIRECT);
    }

    /**
     * 同 {@link #publish(DeviceShadow, String, String, Map, Instant, Mode)}，另指定 FORCE（设备 {@code get}）的回复路由。
     *
     * @param getSource FORCE 时按它下发（{@code get} 的来源：直连为 {@link DownlinkRoute#DIRECT}，经网关为该网关）；
     *                  RESEND / RECONNECT 忽略它，按设备当前在线状态的来源选路由
     */
    public boolean publish(DeviceShadow shadow, String productKey, String deviceKey, Map<String, PropertySpec> model,
                           Instant now, Mode mode, DownlinkRoute getSource) {
        long version = shadow.getVersion() == null ? 0 : shadow.getVersion();
        boolean hasRow = shadow.getDeviceId() != null && version > 0;
        if (mode != Mode.FORCE) {
            long acked = shadow.getAckedVersion() == null ? 0 : shadow.getAckedVersion();
            if (!hasRow || acked >= version || Long.valueOf(version).equals(shadow.getRejectedVersion())) {
                return false;
            }
            Instant threshold = mode == Mode.RECONNECT ? casLimit(shadow) : notSentSince(shadow, version, now);
            if (!store.markSent(shadow.getDeviceId(), version, now, threshold)) {
                return false;
            }
        } else if (version == 0 && !anyWritable(model)) {
            // 从未设过期望值、产品又没有可写属性：version 0 的空文档对设备没有用，不下发
            return false;
        } else if (shadow.getDeviceId() != null) {
            // 节流：同一版本在 get-min-interval 内已下发给该设备时认领失败、不下发（设备会收到那一次或之后的重发）；
            // 版本刚变时同样失败，新版本由修改 / 上线 / 清扫各自下发
            Instant threshold = now.minus(props.getMinInterval()).plusMillis(1);
            if (!store.markSent(shadow.getDeviceId(), version, now, threshold)) {
                log.debug("Shadow get throttled: deviceKey={} version={}", deviceKey, version);
                return false;
            }
        }
        DownlinkRoute route = mode == Mode.FORCE ? getSource : router.current(deviceKey);
        String payload = route.payload(payload(shadow, version, model, now), deviceKey, json);
        downlink.publish(new DownlinkCommand(ID_PREFIX + CommandIds.next().substring(CommandIds.PREFIX.length()),
                productKey, deviceKey, SHADOW_TOPIC, payload, now.plus(ENTRY_TTL).toEpochMilli(),
                DownlinkCommand.Kind.SHADOW, route.topic(SHADOW_TOPIC)));
        if (log.isDebugEnabled()) {
            log.debug("Shadow published: deviceKey={} version={} mode={} gateway={}", deviceKey, version, mode,
                    route.gatewayKey());
        }
        return true;
    }

    /**
     * 非强制下发的认领阈值（markSent 要求 {@code last_sent_at < 阈值}），兼作乐观并发的比较值：
     * <ul>
     *   <li>上次下发的不是当前版本（修改 / 重新下发产生新版本，或从未下发）：阈值取「观察到的 last_sent_at + 1 微秒」
     *   （从未下发取纪元）。行上的版本仍不同时 markSent 不看阈值、总能认领；若在我们读行之后别的实例已下发了这一版本，
     *   last_sent_at 已晚于观察值，认领失败，不重复下发。</li>
     *   <li>同一版本：取 {@code now − 退避 + 1 毫秒}（与 findDue 的 {@code <=} 对齐）与「观察值 + 1 微秒」中较早者。
     *   到期时后者不晚于前者，只有 last_sent_at 仍是我们读到的值才认领——两个清扫实例各自读到同一行、时钟略有先后，
     *   也只有一个成功。</li>
     * </ul>
     */
    private Instant notSentSince(DeviceShadow shadow, long version, Instant now) {
        Instant observed = shadow.getLastSentAt() == null ? null : shadow.getLastSentAt().toInstant();
        Instant casLimit = casLimit(shadow);
        boolean sameVersion = Long.valueOf(version).equals(shadow.getLastSentVersion());
        if (!sameVersion) {
            return casLimit;
        }
        int attempts = shadow.getSendAttempts() == null ? 0 : shadow.getSendAttempts();
        Instant due = now.minus(props.backoff(attempts)).plusMillis(1);
        return observed == null || due.isBefore(casLimit) ? due : casLimit;
    }

    /**
     * 只比较读到的 last_sent_at 的阈值：读到的值 + 1 微秒（从未下发取纪元）。last_sent_at 仍是读到的值才认领，
     * 读行之后已有别人下发则失败。RECONNECT 直接用它（不看退避），RESEND 取它与退避阈值中较早者。
     */
    private static Instant casLimit(DeviceShadow shadow) {
        return shadow.getLastSentAt() == null ? Instant.EPOCH : shadow.getLastSentAt().toInstant().plus(DB_TICK);
    }

    /** 产品是否至少有一个可写属性。 */
    private static boolean anyWritable(Map<String, PropertySpec> model) {
        return model.values().stream().anyMatch(PropertySpec::writable);
    }

    /** 下发文档（spec 4.1）：字段顺序 version、desired、ts；desired 只含当前可写的属性，保持期望值顺序。 */
    private String payload(DeviceShadow shadow, long version, Map<String, PropertySpec> model, Instant now) {
        ObjectNode body = json.createObjectNode();
        body.put("version", version);
        ObjectNode desired = body.putObject("desired");
        if (shadow.getDesired() != null) {
            shadow.getDesired().forEach((id, entry) -> {
                PropertySpec spec = model.get(id);
                if (spec != null && spec.writable() && entry.value() != null) {
                    desired.set(id, entry.value());
                }
            });
        }
        body.put("ts", now.toEpochMilli());
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize shadow payload", e);
        }
    }
}
