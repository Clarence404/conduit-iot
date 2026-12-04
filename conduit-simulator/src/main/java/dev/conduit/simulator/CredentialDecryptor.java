package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 设备侧的在线轮换报文解密（V0.4-B spec 4.3，算法标识 {@value #ALG}），只用 JCA，独立于服务端实现：
 * <ol>
 *   <li>{@code h = hex(SHA-256(salt + 当前密钥))}，salt 取自报文，与平台库中存的哈希相同；</li>
 *   <li>{@code key = SHA-256("conduit-credential-v1:" + h)}（32 字节）；</li>
 *   <li>AES-256-GCM 解密，nonce、密文为标准 Base64，附加认证数据 {@code deviceKey + "|" + id}（UTF-8），
 *   明文即新密钥的 UTF-8 字节。</li>
 * </ol>
 * 本类不记任何日志，调用方也不得记录入参与结果。
 */
public final class CredentialDecryptor {

    /** 协议中的算法标识。 */
    public static final String ALG = "A256GCM-SHA256-v1";

    private static final String KDF_PREFIX = "conduit-credential-v1:";
    private static final int TAG_BITS = 128;

    private CredentialDecryptor() {
    }

    /**
     * 用设备持有的密钥解出报文里的新密钥。
     *
     * @param currentSecret 设备持有的、平台当前认定的密钥（报文是用它的哈希派生的密钥加密的）
     * @param deviceKey     设备 Key（附加认证数据的一部分）
     * @param message       下发报文，需含 {@code id}、{@code alg}、{@code salt}、{@code nonce}、{@code ciphertext}
     * @return 新密钥明文
     * @throws GeneralSecurityException 算法标识不符、字段缺失或不合法、认证标签不符（密钥或附加数据错误）
     */
    public static String decrypt(String currentSecret, String deviceKey, JsonNode message)
            throws GeneralSecurityException {
        if (!ALG.equals(message.path("alg").asText())) {
            throw new GeneralSecurityException("unsupported algorithm");
        }
        String id = text(message, "id");
        String salt = text(message, "salt");
        byte[] nonce;
        byte[] sealed;
        try {
            nonce = Base64.getDecoder().decode(text(message, "nonce"));
            sealed = Base64.getDecoder().decode(text(message, "ciphertext"));
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("malformed base64");
        }
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        String hash = HexFormat.of().formatHex(sha.digest((salt + currentSecret).getBytes(StandardCharsets.UTF_8)));
        byte[] key = sha.digest((KDF_PREFIX + hash).getBytes(StandardCharsets.UTF_8));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD((deviceKey + "|" + id).getBytes(StandardCharsets.UTF_8));
        return new String(cipher.doFinal(sealed), StandardCharsets.UTF_8);
    }

    private static String text(JsonNode message, String field) throws GeneralSecurityException {
        JsonNode value = message.get(field);
        if (value == null || !value.isTextual() || value.asText().isEmpty()) {
            throw new GeneralSecurityException("missing field " + field);
        }
        return value.asText();
    }
}
