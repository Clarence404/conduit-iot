package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Optional;
import java.util.Random;

/**
 * 模拟设备对在线轮换密钥的处理逻辑（不含 MQTT，V0.4-B spec 4.3 的设备侧要求）：
 * <ul>
 *   <li>收到下发报文：已过 {@code expiresAt} 不处理；同一 id 只重发上次的确认；用未生效的新密钥（若有）与当前密钥
 *   依次尝试解密，成功则把新密钥记为「待生效」（<b>不删旧密钥</b>）并回 code=0，失败回 code=1；
 *   {@code rejectsRotation} 的设备恒回 code=1「设备不支持在线轮换」，演示「设备拒绝」；</li>
 *   <li>连接口令：{@link #nextPassword(long)} 先用待生效的新密钥，被拒后回退当前密钥，此后每 60 秒最多再试一次新密钥，
 *   直到报文的 {@code expiresAt}，之后丢弃新密钥；</li>
 *   <li>{@link #connected(String)}：用新密钥连上后才把它变为当前密钥、删除旧密钥。</li>
 * </ul>
 * 新旧密钥只保存在内存（模拟器重启时本来就会经平台管理员重置密钥）。不记录任何密钥、密文。
 * 一个实例对应一台设备，线程安全由 synchronized 保证。
 */
public final class CredentialResponder {

    private static final Logger log = LoggerFactory.getLogger(CredentialResponder.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 新密钥被拒后再次尝试的最短间隔（协议规定 60 秒）。 */
    static final long DEFAULT_RETRY_MILLIS = 60_000;
    private static final int CODE_REJECTED = 1;
    private static final String REJECT_MESSAGE = "设备不支持在线轮换";
    private static final String DECRYPT_MESSAGE = "解密失败";

    private final String deviceKey;
    private final boolean rejectsRotation;
    private final Random random;
    private final long retryMillis;

    /** 当前密钥：平台认定的、用新密钥连上之前一直有效的密钥。 */
    private String currentSecret;
    /** 未生效的新密钥，没有为 null。 */
    private String pendingSecret;
    private long pendingExpiresAt;
    /** 新密钥上次被拒的时刻，-1 表示还没被拒过（可立即尝试）。 */
    private long pendingRejectedAt = -1;
    private String lastId;
    private byte[] lastAck;

    /**
     * @param deviceKey       设备 Key（解密的附加认证数据）
     * @param initialSecret   启动时持有的密钥
     * @param rejectsRotation 是否恒拒绝轮换（演示「设备拒绝」）
     */
    public CredentialResponder(String deviceKey, String initialSecret, boolean rejectsRotation, Random random) {
        this(deviceKey, initialSecret, rejectsRotation, random, DEFAULT_RETRY_MILLIS);
    }

    /** 同上，可指定新密钥被拒后的重试间隔（测试用较短值）。 */
    public CredentialResponder(String deviceKey, String initialSecret, boolean rejectsRotation, Random random,
                               long retryMillis) {
        this.deviceKey = deviceKey;
        this.currentSecret = initialSecret;
        this.rejectsRotation = rejectsRotation;
        this.random = random;
        this.retryMillis = retryMillis;
    }

    /** 回复前的随机延迟（毫秒，200～800），模拟设备保存密钥的耗时。 */
    public long replyDelayMillis() {
        return 200 + random.nextInt(601);
    }

    /**
     * 处理一条下发的轮换报文。
     *
     * @param payload 下发载荷
     * @param now     当前时刻（毫秒），与报文的 expiresAt 比较
     * @return 要发到 up/credential 的确认；载荷非法、缺 id 或已过期时为空，不改变任何状态
     */
    public synchronized Optional<byte[]> handle(byte[] payload, long now) {
        JsonNode root;
        try {
            root = JSON.readTree(payload);
        } catch (IOException | RuntimeException e) {
            log.debug("Ignoring unparseable credential payload");
            return Optional.empty();
        }
        if (root == null || !root.path("id").isTextual() || root.path("id").asText().isEmpty()) {
            log.debug("Ignoring credential payload without an id");
            return Optional.empty();
        }
        String id = root.get("id").asText();
        if (id.equals(lastId)) {
            return Optional.of(lastAck);
        }
        if (!root.path("expiresAt").isIntegralNumber() || now > root.get("expiresAt").asLong()) {
            log.debug("Ignoring expired or malformed credential message id={}", id);
            return Optional.empty();
        }
        byte[] ack;
        if (rejectsRotation) {
            ack = ack(id, CODE_REJECTED, REJECT_MESSAGE);
        } else {
            String newSecret = decrypt(root);
            if (newSecret == null) {
                ack = ack(id, CODE_REJECTED, DECRYPT_MESSAGE);
            } else {
                pendingSecret = newSecret;
                pendingExpiresAt = root.get("expiresAt").asLong();
                pendingRejectedAt = -1;
                ack = ack(id, 0, null);
                log.debug("Credential rotation {} stored for device {}", id, deviceKey);
            }
        }
        lastId = id;
        lastAck = ack;
        return Optional.of(ack);
    }

    /** 先用未生效的新密钥、再用当前密钥尝试解密；都失败返回 null。 */
    private String decrypt(JsonNode message) {
        if (pendingSecret != null) {
            try {
                return CredentialDecryptor.decrypt(pendingSecret, deviceKey, message);
            } catch (GeneralSecurityException ignored) {
                // 平台总是用它认定的当前密钥加密，未生效的新密钥解不开是常态，接着试当前密钥
            }
        }
        try {
            return CredentialDecryptor.decrypt(currentSecret, deviceKey, message);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    /**
     * 下一次连接应使用的口令：有未过期的新密钥、且从未被拒或距上次被拒已满重试间隔时用新密钥，否则用当前密钥。
     * 新密钥已过期则在此丢弃。
     */
    public synchronized String nextPassword(long now) {
        if (pendingSecret != null && now > pendingExpiresAt) {
            pendingSecret = null;
        }
        if (pendingSecret != null && retryDue(now)) {
            return pendingSecret;
        }
        return currentSecret;
    }

    /**
     * 已连上的会话是否该改用新密钥重连：有未过期的新密钥、本次连接用的不是它、且已到重试时间。
     *
     * @param usedPassword 当前连接使用的口令
     */
    public synchronized boolean shouldSwitch(String usedPassword, long now) {
        return pendingSecret != null && now <= pendingExpiresAt && !pendingSecret.equals(usedPassword)
                && retryDue(now);
    }

    private boolean retryDue(long now) {
        return pendingRejectedAt < 0 || now - pendingRejectedAt >= retryMillis;
    }

    /** 用 usedPassword 连上了：若它是新密钥，则新密钥成为当前密钥，旧密钥删除。 */
    public synchronized void connected(String usedPassword) {
        if (pendingSecret != null && pendingSecret.equals(usedPassword)) {
            currentSecret = pendingSecret;
            pendingSecret = null;
            pendingRejectedAt = -1;
            log.debug("Device {} connected with the rotated secret, old secret dropped", deviceKey);
        }
    }

    /** 用 usedPassword 连接被平台拒绝：若它是新密钥，记下时刻，之后回退当前密钥、过重试间隔再试。 */
    public synchronized void rejected(String usedPassword, long now) {
        if (pendingSecret != null && pendingSecret.equals(usedPassword)) {
            pendingRejectedAt = now;
            log.debug("Device {} was refused with the new secret, falling back", deviceKey);
        }
    }

    private static byte[] ack(String id, int code, String message) {
        ObjectNode out = JSON.createObjectNode().put("id", id).put("code", code);
        if (message != null) {
            out.put("message", message);
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }
}
