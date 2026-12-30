package dev.conduit.server.mqttauth;

import dev.conduit.server.device.DeviceIdentity;
import dev.conduit.server.device.DeviceIdentityLookup;
import dev.conduit.server.security.SecretHasher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * MQTT 连接鉴权逻辑：判定 EMQX 上的连接是 conduit-transport（超级用户）还是合法设备。
 * 位于 设备 -MQTT-> EMQX 的入口，由 {@link MqttAuthController} 回调；设备以 deviceKey 为用户名/clientId、deviceSecret 为密码。
 * 每次结论按原因计入 {@code conduit.mqtt.auth{result, reason}}：按 EMQX 协议拒绝也回 HTTP 200，
 * EMQX 自身只知放行/拒绝，原因只有这里知道。
 */
@Service
public class MqttAuthService {

    /**
     * 鉴权结论。
     *
     * @param allow     是否允许连接
     * @param superuser 是否超级用户（仅 transport，不受 topic ACL 限制）
     */
    public record Decision(boolean allow, boolean superuser) {
        public static final Decision DENY = new Decision(false, false);
    }

    /** 鉴权结论的原因，即计数器的 reason 标签；取值有限，不含 clientId 等高基数内容。 */
    enum Outcome {
        TRANSPORT(true), DEVICE(true),
        /** 以待生效密钥放行（V0.4-B 在线轮换：本次完成提升，或别的连接刚提升）。 */
        DEVICE_PENDING_SECRET(true),
        MISSING_CREDENTIALS(false), TRANSPORT_REJECTED(false), CLIENT_ID_MISMATCH(false),
        UNKNOWN_DEVICE(false),
        /** 设备已退役（不可逆），先于停用判断。 */
        DEVICE_RETIRED(false),
        DEVICE_DISABLED(false), TENANT_DISABLED(false), WRONG_SECRET(false),
        /** 设备连到了只供 transport 使用的内部监听器（EMQX 的 tcp:internal，所属 zone 信箱与队列更宽松）。 */
        DEVICE_ON_INTERNAL_LISTENER(false);

        final boolean allow;

        Outcome(boolean allow) {
            this.allow = allow;
        }
    }

    static final String INTERNAL_CLIENT_PREFIX = "conduit-";
    private static final Logger log = LoggerFactory.getLogger(MqttAuthService.class);

    private final MqttAuthProperties props;
    private final DeviceIdentityLookup lookup;
    private final SecretHasher hasher;
    private final CredentialPromotion promotion;
    private final Map<Outcome, Counter> counters = new EnumMap<>(Outcome.class);

    /** 启动即注册全部原因的计数器，从未发生的原因在 Prometheus 里是 0 而不是没有序列。 */
    public MqttAuthService(MqttAuthProperties props, DeviceIdentityLookup lookup, SecretHasher hasher,
                           CredentialPromotion promotion, MeterRegistry meters) {
        this.props = props;
        this.lookup = lookup;
        this.hasher = hasher;
        this.promotion = promotion;
        for (Outcome o : Outcome.values()) {
            counters.put(o, Counter.builder("conduit.mqtt.auth")
                    .description("MQTT 连接鉴权结论，按原因")
                    .tag("result", o.allow ? "allow" : "deny")
                    .tag("reason", o.name().toLowerCase())
                    .register(meters));
        }
    }

    /**
     * 判定一次连接。参数任一为 null 即拒绝。
     * <ul>
     *   <li>用户名等于配置的 transport 用户名：须密码一致且 clientId 以 {@code conduit-} 开头，通过则为超级用户；</li>
     *   <li>否则按设备处理：clientId 必须等于用户名（即 deviceKey），依次判断不存在 → 已退役 → 停用 → 租户停用 →
     *   当前密钥 → 待生效密钥。待生效密钥匹配时经 {@link CredentialPromotion} 锁库复核后提升，从不仅凭缓存放行。</li>
     * </ul>
     * 拒绝原因只记 debug 日志与计数器，不返回给调用方。
     */
    public Decision authenticate(String clientId, String username, String password) {
        return authenticate(clientId, username, password, false);
    }

    /**
     * 同 {@link #authenticate(String, String, String)}，并区分连接来自哪个 EMQX 监听器。
     * 内部监听器（{@code internalListener = true}）只许 transport 连接：其 zone 的信箱与会话队列放宽，
     * 设备若能连上就能借它占用 EMQX 内存，所以用户名不是 transport 的一律拒绝（原因 device_on_internal_listener）。
     * transport 连设备监听器仍然放行（回退与老部署兼容）。
     *
     * @param internalListener EMQX 回调请求头 {@code X-Conduit-Listener: internal} 时为 true；该请求头写死在
     *                         内部监听器的鉴权链配置里，设备无法伪造
     */
    public Decision authenticate(String clientId, String username, String password, boolean internalListener) {
        if (clientId == null || username == null || password == null) {
            return deny(Outcome.MISSING_CREDENTIALS, clientId);
        }
        if (internalListener && !username.equals(props.transportUsername())) {
            return deny(Outcome.DEVICE_ON_INTERNAL_LISTENER, clientId);
        }
        if (username.equals(props.transportUsername())) {
            boolean ok = props.transportPassword() != null && !props.transportPassword().isBlank()
                    && constantEquals(password, props.transportPassword())
                    && clientId.startsWith(INTERNAL_CLIENT_PREFIX);
            if (ok) {
                log.debug("MQTT auth allowed for {} as transport superuser", clientId);
                counters.get(Outcome.TRANSPORT).increment();
                return new Decision(true, true);
            }
            return deny(Outcome.TRANSPORT_REJECTED, clientId);
        }
        if (!clientId.equals(username)) {
            return deny(Outcome.CLIENT_ID_MISMATCH, clientId);
        }
        Optional<DeviceIdentity> identity = lookup.findForMqtt(username);
        if (identity.isEmpty()) {
            return deny(Outcome.UNKNOWN_DEVICE, clientId);
        }
        DeviceIdentity d = identity.get();
        if (d.retired()) {
            return deny(Outcome.DEVICE_RETIRED, clientId);
        }
        if (!d.enabled()) {
            return deny(Outcome.DEVICE_DISABLED, clientId);
        }
        if (!d.tenantActive()) {
            return deny(Outcome.TENANT_DISABLED, clientId);
        }
        if (hasher.matchesVerifier(password, d.secretSalt(), d.secretVerifier())) {
            log.debug("MQTT auth allowed for {} as device (productKey={})", clientId, d.productKey());
            counters.get(Outcome.DEVICE).increment();
            return new Decision(true, false);
        }
        if (d.hasPending() && hasher.matchesVerifier(password, d.pendingSalt(), d.pendingVerifier())) {
            return authenticatePending(d, password, clientId);
        }
        return deny(Outcome.WRONG_SECRET, clientId);
    }

    /**
     * 校验 HTTP 上报的设备密钥（V1.1-A），规则与计数同 MQTT 连接。
     *
     * @return 通过时为设备的产品 Key，否则为空；transport 自己的账号也视为不通过
     */
    public Optional<String> authenticateDevice(String deviceKey, String secret) {
        Decision decision = authenticate(deviceKey, deviceKey, secret);
        if (!decision.allow() || decision.superuser()) {
            return Optional.empty();
        }
        return lookup.findForMqtt(deviceKey).map(DeviceIdentity::productKey);
    }

    /**
     * 缓存显示口令匹配待生效密钥：交给 {@link CredentialPromotion} 锁库复核。提升成功或库中当前密钥已是该口令时放行
     * （device_pending_secret）；库中不匹配或数据库不可用时拒绝（wrong_secret），设备按协议回退旧密钥。
     */
    private Decision authenticatePending(DeviceIdentity d, String password, String clientId) {
        CredentialPromotion.Result result = promotion.promote(d, password);
        return switch (result) {
            case PROMOTED, ALREADY_CURRENT -> {
                log.debug("MQTT auth allowed for {} with pending secret ({})", clientId, result);
                counters.get(Outcome.DEVICE_PENDING_SECRET).increment();
                yield new Decision(true, false);
            }
            case REJECTED, UNAVAILABLE -> deny(Outcome.WRONG_SECRET, clientId);
        };
    }

    /** 常量时间字符串比较，防止通过响应耗时推测 token / 密码。 */
    public static boolean constantEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private Decision deny(Outcome reason, String clientId) {
        log.debug("MQTT auth denied for {}: {}", clientId, reason);
        counters.get(reason).increment();
        return Decision.DENY;
    }
}
