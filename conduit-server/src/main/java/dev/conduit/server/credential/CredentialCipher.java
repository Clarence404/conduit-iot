package dev.conduit.server.credential;

import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 在线轮换下发报文的加密（V0.4-B spec 4.3，算法标识 {@value #ALG}）。
 * <ul>
 *   <li>派生：{@code key = SHA-256("conduit-credential-v1:" + h)}（32 字节），h 为设备当前密钥的哈希
 *   {@code hex(SHA-256(salt + 当前密钥))}——平台库里存的正是它，设备由旧明文密钥与报文里的盐自行算出；</li>
 *   <li>加密：AES-256-GCM，nonce 12 字节、每条随机，附加认证数据 {@code deviceKey + "|" + id}（UTF-8），
 *   明文为新密钥的 UTF-8 字节，密文末尾带 16 字节标签；nonce 与密文用标准 Base64（带填充）。</li>
 * </ul>
 * 只拿到 Redis（下行流与身份缓存）的人解不开：派生密钥的输入只在 PostgreSQL。本类不记任何日志，
 * 调用方也不得记录入参（哈希、新密钥）与输出（nonce、密文）。
 */
@Component
public class CredentialCipher {

    /** 协议中的算法标识。 */
    public static final String ALG = "A256GCM-SHA256-v1";

    private static final String KDF_PREFIX = "conduit-credential-v1:";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecureRandom random = new SecureRandom();

    /**
     * 加密结果。
     *
     * @param nonce      12 字节随机数，Base64
     * @param ciphertext 密文（含 16 字节 GCM 标签），Base64
     */
    public record Envelope(String nonce, String ciphertext) {
    }

    /**
     * 由设备当前密钥的哈希派生 32 字节对称密钥：{@code SHA-256("conduit-credential-v1:" + currentHash)}。
     *
     * @param currentHash 当前密钥哈希（小写十六进制）
     */
    public static byte[] deriveKey(String currentHash) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest((KDF_PREFIX + currentHash).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 用当前密钥哈希派生的密钥加密新密钥。
     *
     * @param currentHash 设备当前密钥的哈希
     * @param deviceKey   设备 Key（附加认证数据的一部分，防止报文被挪给别的设备）
     * @param rotationId  轮换 id（附加认证数据的一部分，防止报文被挪给别的轮换）
     * @param newSecret   新密钥明文
     * @return nonce 与密文（Base64）
     */
    public Envelope encrypt(String currentHash, String deviceKey, String rotationId, String newSecret) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(deriveKey(currentHash), "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD((deviceKey + "|" + rotationId).getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(newSecret.getBytes(StandardCharsets.UTF_8));
            Base64.Encoder b64 = Base64.getEncoder();
            return new Envelope(b64.encodeToString(nonce), b64.encodeToString(sealed));
        } catch (GeneralSecurityException e) {
            // 不带原异常消息以外的任何材料
            throw new IllegalStateException("AES-GCM unavailable: " + e.getClass().getName(), e);
        }
    }
}
