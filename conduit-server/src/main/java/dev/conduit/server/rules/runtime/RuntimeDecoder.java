package dev.conduit.server.rules.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.UplinkVia;
import dev.conduit.common.message.RawMessageCodec;
import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.pipeline.DeadReason;
import dev.conduit.server.pipeline.DecodeException;
import dev.conduit.server.pipeline.GatewayBinding;
import dev.conduit.server.pipeline.IngestSource;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.presence.PresenceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 规则运行时的解码（spec 6.1）：与入库相同的「身份 → 解码器 SPI → 物模型校验」，得到设备 + ts + 类型化测点。
 * 身份按批一次取（复用入库的身份缓存，MGET 批量取可信 tenantId），解码与校验经
 * {@link TelemetryIngestor#prepare(String, RawMessage, IngestSource, DeviceIdentity)}（来源 {@link IngestSource#RULES}，
 * 不记校验日志、不计入库指标）。不合格的测点同样剔除。
 *
 * <p>运行时不写死信（入库已经写了）：不能处理的消息跳过并计 {@code conduit.rules.runtime.skipped{reason}}。
 * 属性以外的类型（上下线、指令回执等）原样带类型与时间交给处理器：上下线事件取 {@code connected_at} /
 * {@code disconnected_at}，其余与缺省时取平台接收时间；测点为空。所有类型都先校验身份（存在、租户启用、设备启用），
 * 因为事件需要可信的 tenantId。
 *
 * <p>经网关的子设备消息（V0.4-D spec 6.3）先做绑定校验（{@link GatewayBinding#verifyStrict}），不合格跳过并计
 * {@code skipped{SUB_DEVICE_NOT_BOUND}}，否则越权数据会进入规则状态与告警；通过后 productKey 取子设备身份，与直连同路处理。
 * 与入库不同，经网关的下线<b>不豁免</b>绑定校验，只有 server 写出的级联 / 解绑下线（属性 {@code source} 为
 * {@code cascade} / {@code unbind}）例外：入库的在线状态有 via 守护，规则状态没有（终审 I1）。
 * 每个事件带 {@code via}（{@code direct} 或 {@code gateway:{gwDk}}），处理器据此区分来源。
 *
 * <p>身份查询的基础设施错误（Redis、数据库不可用）原样抛出，由调用方按可重试错误处理。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RuntimeDecoder {

    private static final Logger log = LoggerFactory.getLogger(RuntimeDecoder.class);

    /** 跳过原因（指标标签）。 */
    public enum SkipReason {
        /** 设备不存在（含产品不存在）。 */
        UNKNOWN_DEVICE,
        /** 设备所属租户已停用。 */
        TENANT_DISABLED,
        /** 设备已停用或退役。 */
        DEVICE_DISABLED,
        /** 信封损坏、产品不一致、解码失败或全部测点被拒。 */
        DECODE_FAILED,
        /** 经网关上报的子设备消息未通过绑定校验（V0.4-D，规则同入库，见 {@link GatewayBinding}）。 */
        SUB_DEVICE_NOT_BOUND
    }

    /**
     * 一条消息的解码结果：event 与 skip 恰有一个非空。
     *
     * @param id        流条目 id
     * @param deviceKey 设备 Key；信封损坏时可能为 null
     * @param event     解码得到的事件
     * @param skip      跳过原因
     */
    public record DecodedOrSkip(String id, String deviceKey, DeviceEvent event, SkipReason skip) {
    }

    private final TelemetryIngestor ingestor;
    private final RuleRuntimeMetrics metrics;
    private final ObjectMapper objectMapper;

    public RuntimeDecoder(TelemetryIngestor ingestor, RuleRuntimeMetrics metrics, ObjectMapper objectMapper) {
        this.ingestor = ingestor;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
    }

    /**
     * 解码一批流条目，返回与入参等长同序的结果；跳过的条目按原因计数。
     *
     * @throws RuntimeException 身份批量查询失败（基础设施错误，可重试）
     */
    public List<DecodedOrSkip> decode(List<MapRecord<String, String, String>> records) {
        List<RawMessage> messages = new ArrayList<>(records.size());
        Set<String> keys = new LinkedHashSet<>();
        for (MapRecord<String, String, String> r : records) {
            RawMessage m;
            try {
                m = RawMessageCodec.fromFields(r.getValue());
            } catch (IllegalArgumentException e) {
                m = null;
            }
            messages.add(m);
            if (m != null) {
                GatewayBinding.collectKeys(m, keys);
            }
        }
        Map<String, DeviceIdentity> identities = keys.isEmpty() ? Map.of() : ingestor.findIdentities(keys);
        List<DecodedOrSkip> out = new ArrayList<>(records.size());
        for (int i = 0; i < records.size(); i++) {
            String id = records.get(i).getId().getValue();
            RawMessage m = messages.get(i);
            DecodedOrSkip result = m == null
                    ? skip(id, null, SkipReason.DECODE_FAILED)
                    : decodeOne(id, m, identities);
            out.add(result);
        }
        return out;
    }

    private DecodedOrSkip decodeOne(String id, RawMessage raw, Map<String, DeviceIdentity> identities) {
        RawMessage m;
        try {
            m = GatewayBinding.verifyStrict(raw, identities);
        } catch (DecodeException e) {
            return skip(id, raw.deviceKey(), SkipReason.SUB_DEVICE_NOT_BOUND);
        }
        DeviceIdentity identity = identities.get(m.deviceKey());
        if (identity == null) {
            return skip(id, m.deviceKey(), SkipReason.UNKNOWN_DEVICE);
        }
        if (!identity.tenantActive()) {
            return skip(id, m.deviceKey(), SkipReason.TENANT_DISABLED);
        }
        if (!identity.enabled()) {
            return skip(id, m.deviceKey(), SkipReason.DEVICE_DISABLED);
        }
        String gw = GatewayBinding.gatewayKey(m);
        // HTTP 与 CoAP 在规则里算同一种来源：设备换着用时，超时离线仍要对得上
        String via = UplinkVia.connectionless(m) != null ? PresenceStore.VIA_HTTP
                : gw == null ? PresenceStore.VIA_DIRECT : PresenceStore.viaGateway(gw);
        if (m.type() == MessageType.PROPERTY) {
            try {
                TelemetryIngestor.Prepared p = ingestor.prepare(id, m, IngestSource.RULES, identity);
                return new DecodedOrSkip(id, m.deviceKey(), new DeviceEvent(id, identity.tenantId(),
                        identity.productKey(), identity.deviceKey(), m.type(), p.point().ts(), m.receivedAt(),
                        p.point().fields(), false, via), null);
            } catch (DecodeException e) {
                return skip(id, m.deviceKey(), reasonOf(e.reason()));
            }
        }
        return new DecodedOrSkip(id, m.deviceKey(), new DeviceEvent(id, identity.tenantId(), identity.productKey(),
                identity.deviceKey(), m.type(), eventTime(m), m.receivedAt(), Map.of(), false, via), null);
    }

    /** 上下线事件取 EMQX 的事件时间（缺失、非数字或 payload 不是 JSON 时取平台接收时间）；其他类型取平台接收时间。 */
    private long eventTime(RawMessage m) {
        String field = switch (m.type()) {
            case PRESENCE_CONNECTED -> "connected_at";
            case PRESENCE_DISCONNECTED -> "disconnected_at";
            default -> null;
        };
        if (field == null || m.payload().length == 0) {
            return m.receivedAt();
        }
        try {
            JsonNode root = objectMapper.readTree(m.payload());
            JsonNode t = root == null ? null : root.get(field);
            return t != null && t.canConvertToLong() ? t.asLong() : m.receivedAt();
        } catch (IOException e) {
            return m.receivedAt();
        }
    }

    private static SkipReason reasonOf(DeadReason reason) {
        return switch (reason) {
            case UNKNOWN_DEVICE -> SkipReason.UNKNOWN_DEVICE;
            case TENANT_DISABLED -> SkipReason.TENANT_DISABLED;
            case DEVICE_DISABLED -> SkipReason.DEVICE_DISABLED;
            default -> SkipReason.DECODE_FAILED;
        };
    }

    private DecodedOrSkip skip(String id, String deviceKey, SkipReason reason) {
        metrics.skipped(reason.name());
        log.debug("Rules runtime skipped {} (deviceKey={}): {}", id, deviceKey, reason);
        return new DecodedOrSkip(id, deviceKey, null, reason);
    }
}
