package dev.conduit.server.webhook;

import dev.conduit.server.auth.JwtProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 推送的密钥处理（V0.7-B spec 第 4、6 节）：生成签名密钥、签名，以及签名密钥与 Authorization 值的加密存储。
 * <p>签名要用原文，不能只存哈希，因此以 {@code SHA-256("conduit-webhook-v1:" + CONDUIT_JWT_SECRET)} 为密钥做 AES-256-GCM；
 * 附加数据为租户与用途，密文不能挪给别的租户或当别的字段用。更换 CONDUIT_JWT_SECRET 后解不开，{@link #decrypt} 抛
 * {@link UnreadableException}，由发送方停发并提示重新生成。入参与结果都不得写日志。
 */
@Component
public class WebhookCrypto {

    /** 用途（附加数据的一部分）。 */
    public enum Use { SECRET, AUTHORIZATION, PASSWORD }

    /** 密文解不开：主密钥已更换或数据损坏。 */
    public static class UnreadableException extends Exception {
        UnreadableException(Throwable cause) {
            super("webhook secret unreadable", cause);
        }
    }

    private static final String SECRET_PREFIX = "whsec_";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    public WebhookCrypto(JwtProperties jwt) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("conduit-webhook-v1:" + jwt.jwtSecret()).getBytes(StandardCharsets.UTF_8));
            this.key = new SecretKeySpec(digest, "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 新的签名密钥：{@code whsec_} + 32 字节随机数的 base64url。 */
    public String newSecret() {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        return SECRET_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /** 加密为 {@code base64(nonce + 密文 + 标签)}。 */
    public String encrypt(long tenantId, Use use, String plain) {
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, nonce, tenantId, use).doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(NONCE_BYTES + sealed.length).put(nonce)
                    .put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 解密；null 原样返回。 */
    public String decrypt(long tenantId, Use use, String sealed) throws UnreadableException {
        if (sealed == null) {
            return null;
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(sealed);
            byte[] nonce = java.util.Arrays.copyOf(bytes, NONCE_BYTES);
            return new String(cipher(Cipher.DECRYPT_MODE, nonce, tenantId, use)
                    .doFinal(bytes, NONCE_BYTES, bytes.length - NONCE_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new UnreadableException(e);
        }
    }

    private Cipher cipher(int mode, byte[] nonce, long tenantId, Use use) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
        c.updateAAD((tenantId + "|" + use).getBytes(StandardCharsets.UTF_8));
        return c;
    }

    /**
     * 签名请求头的值：{@code v1=<hex(HMAC-SHA256(密钥, 时间戳 + "." + 正文))>}；换密钥后的过渡期内另带旧密钥的签名，逗号分隔。
     *
     * @param previous 旧密钥，没有或已过期为 null
     */
    public static String signature(String secret, String previous, long timestamp, String body) {
        String s = "v1=" + hmac(secret, timestamp, body);
        return previous == null ? s : s + ",v1=" + hmac(previous, timestamp, body);
    }

    private static String hmac(String secret, long timestamp, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
