package dev.conduit.server.security;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * 设备密钥哈希：SHA-256(salt + secret)。不用 bcrypt，避免重连风暴时鉴权 CPU 过载；
 * 密钥本身是 32 位随机串，熵足够，不需要慢哈希。
 * <p>V0.4-B 增加校验值 {@code hex(SHA-256(哈希))}：身份缓存只存校验值，因为哈希本身是轮换下发时派生对称密钥的材料。
 */
@Component
public class SecretHasher {

    private final SecureRandom random = new SecureRandom();

    /** 生成 16 字节随机盐，十六进制表示。 */
    public String newSalt() {
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        return HexFormat.of().formatHex(salt);
    }

    /** 计算 SHA-256(salt + secret) 并以十六进制返回。 */
    public String hash(String secret, String salt) {
        return sha256Hex(salt + secret);
    }

    /** 校验密钥是否与已存哈希一致，使用常量时间比较。 */
    public boolean matches(String secret, String salt, String expectedHash) {
        return MessageDigest.isEqual(
                hash(secret, salt).getBytes(StandardCharsets.UTF_8),
                expectedHash.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 哈希的校验值：{@code hex(SHA-256(hash 的 UTF-8))}，小写十六进制。与身份 SQL 中
     * {@code encode(sha256(convert_to(secret_hash, 'UTF8')), 'hex')} 结果一致。
     */
    public String verifier(String hash) {
        return sha256Hex(hash);
    }

    /**
     * 校验密钥是否与已存校验值一致：由口令与盐算出哈希，再算校验值，常量时间比较。verifier 为 null 时返回 false。
     */
    public boolean matchesVerifier(String secret, String salt, String verifier) {
        if (secret == null || salt == null || verifier == null) {
            return false;
        }
        return MessageDigest.isEqual(
                verifier(hash(secret, salt)).getBytes(StandardCharsets.UTF_8),
                verifier.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
