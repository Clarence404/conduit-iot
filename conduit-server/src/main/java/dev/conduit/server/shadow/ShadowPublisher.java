package dev.conduit.server.shadow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.conduit.common.command.DownlinkBus;
import dev.conduit.common.command.DownlinkCommand;
import dev.conduit.server.command.CommandIds;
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
 * <p>认领阈值：
 * <ul>
 *   <li>{@code force = false}：已确认当前版本、或设备已拒绝当前版本时不下发；当前版本从未下发过则总能认领
 *   （修改 / 重新下发产生新版本走这里）；同一版本须距上次下发超过退避（30 秒 × 2^(次数-1)，封顶 10 分钟，
 *   与 {@code ShadowSweepMapper.findDue} 一致），多实例同时调用只有一个成功。</li>
 *   <li>{@code force = true}（设备 {@code get}，也适合上线触发）：不受退避与确认 / 拒绝限制，总是下发；
 *   仍以「不早于此刻」为阈值调用 markSent 记录下发（认领失败也照发：设备按版本去重，多发一次无害）。
 *   设备从未设过期望值（无影子行或版本 0）时下发 version 0、desired 为空对象的文档，不记录。</li>
 * </ul>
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
    static final Duration BACKOFF_BASE = Duration.ofSeconds(30);
    static final Duration BACKOFF_CAP = Duration.ofMinutes(10);

    private final ShadowStore store;
    private final DownlinkBus downlink;
    private final ObjectMapper json;

    public ShadowPublisher(ShadowStore store, DownlinkBus downlink, ObjectMapper json) {
        this.store = store;
        this.downlink = downlink;
        this.json = json;
    }

    /**
     * 认领并下发设备的当前期望值文档。下发前按当前物模型去掉已删除或不可写的属性。
     *
     * @param shadow     影子行（由调用方刚读出或刚保存；可为 version 0 的临时对象）
     * @param productKey 产品 Key
     * @param deviceKey  设备 Key
     * @param model      产品当前物模型属性
     * @param now        下发时刻（报文 ts、认领时间与条目过期的基准）
     * @param force      见类注释
     * @return 是否写入了下行流；false 表示按规则不需下发或已被别的实例认领
     * @throws RuntimeException 写下行流失败（结果未知）
     */
    public boolean publish(DeviceShadow shadow, String productKey, String deviceKey, Map<String, PropertySpec> model,
                           Instant now, boolean force) {
        long version = shadow.getVersion() == null ? 0 : shadow.getVersion();
        boolean hasRow = shadow.getDeviceId() != null && version > 0;
        if (!force) {
            long acked = shadow.getAckedVersion() == null ? 0 : shadow.getAckedVersion();
            if (!hasRow || acked >= version || Long.valueOf(version).equals(shadow.getRejectedVersion())) {
                return false;
            }
            if (!store.markSent(shadow.getDeviceId(), version, now, notSentSince(shadow, version, now))) {
                return false;
            }
        } else if (hasRow) {
            // 阈值取「此刻之后」：只要上次下发早于此刻就认领；失败（时钟偏差或版本刚变）也照发
            store.markSent(shadow.getDeviceId(), version, now, now.plusMillis(1));
        }
        String payload = payload(shadow, version, model, now);
        downlink.publish(new DownlinkCommand(ID_PREFIX + CommandIds.next().substring(CommandIds.PREFIX.length()),
                productKey, deviceKey, SHADOW_TOPIC, payload, now.plus(ENTRY_TTL).toEpochMilli(),
                DownlinkCommand.Kind.SHADOW));
        if (log.isDebugEnabled()) {
            log.debug("Shadow published: deviceKey={} version={} force={}", deviceKey, version, force);
        }
        return true;
    }

    /**
     * 同一版本已下发 n 次后的退避：{@code min(30 秒 × 2^(n-1), 10 分钟)}；n ≤ 1 为 30 秒。
     */
    static Duration backoff(int attempts) {
        int exp = Math.min(Math.max(attempts - 1, 0), 10);
        Duration d = BACKOFF_BASE.multipliedBy(1L << exp);
        return d.compareTo(BACKOFF_CAP) > 0 ? BACKOFF_CAP : d;
    }

    /** 非强制下发的认领阈值：同一版本须 last_sent_at 不晚于 now − 退避（与 findDue 的 {@code <=} 对齐，故 +1 毫秒）。 */
    private static Instant notSentSince(DeviceShadow shadow, long version, Instant now) {
        int attempts = shadow.getSendAttempts() == null ? 0 : shadow.getSendAttempts();
        boolean sameVersion = Long.valueOf(version).equals(shadow.getLastSentVersion());
        // 版本变化时 markSent 不看阈值；同一版本按已下发次数退避
        return sameVersion ? now.minus(backoff(attempts)).plusMillis(1) : now;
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
