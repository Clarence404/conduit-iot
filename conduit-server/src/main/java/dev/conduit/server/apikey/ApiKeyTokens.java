package dev.conduit.server.apikey;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * API 密钥文本的生成、解析与校验（V0.7-A spec 5.1），纯函数。
 * <p>文本形如 {@code cdk_<keyId>_<secret>}：keyId 为 12 位小写 base32（{@code a-z2-7}，60 位随机），secret 为 32 字节随机数的
 * base64url（无填充，43 位）。库里只存 keyId 与 {@code 小写 hex(SHA-256(secret))}：secret 是 256 位随机数，不需要慢哈希；
 * 比较用常量时间（{@link MessageDigest#isEqual}）。
 * <p>本类返回的 secret、token 与哈希都不得写日志；日志里只能出现经 {@link #safeKeyIdForLog} 清洗的 keyId。
 */
public final class ApiKeyTokens {

    /** 密钥文本前缀：便于秘密扫描工具识别，也让认证过滤器与 JWT 区分。 */
    public static final String PREFIX = "cdk_";

    /** 平台密钥前缀：从文本即可与租户密钥区分。 */
    public static final String PLATFORM_PREFIX = "cdp_";

    private static final char[] BASE32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();
    private static final int KEY_ID_LENGTH = 12;
    private static final int SECRET_BYTES = 32;
    private static final Pattern TOKEN = Pattern.compile("^cdk_([a-z2-7]{12})_([A-Za-z0-9_-]{43})$");
    private static final Pattern PLATFORM_TOKEN = Pattern.compile("^cdp_([a-z2-7]{12})_([A-Za-z0-9_-]{43})$");
    private static final int LOG_KEY_ID_MAX = 16;

    /**
     * 新生成的密钥。
     *
     * @param keyId      公开标识
     * @param secret     秘密部分（只在创建响应中以 token 形式出现一次）
     * @param token      完整文本 {@code cdk_<keyId>_<secret>}
     * @param secretHash 存库的 SHA-256 小写十六进制
     */
    public record Generated(String keyId, String secret, String token, String secretHash) {
        /** 不在 toString 中输出 secret / token / 哈希。 */
        @Override
        public String toString() {
            return "Generated[keyId=" + keyId + "]";
        }
    }

    /** 解析出的密钥文本两部分。 */
    public record Parsed(String keyId, String secret) {
        /** 不在 toString 中输出 secret。 */
        @Override
        public String toString() {
            return "Parsed[keyId=" + keyId + "]";
        }
    }

    private ApiKeyTokens() {
    }

    /** 用给定随机源生成一把新的租户密钥。 */
    public static Generated generate(SecureRandom random) {
        return generate(random, PREFIX);
    }

    /** 用给定随机源生成一把新的平台密钥（{@code cdp_}），其余格式同租户密钥。 */
    public static Generated generatePlatform(SecureRandom random) {
        return generate(random, PLATFORM_PREFIX);
    }

    private static Generated generate(SecureRandom random, String prefix) {
        long bits = random.nextLong();
        char[] id = new char[KEY_ID_LENGTH];
        for (int i = 0; i < KEY_ID_LENGTH; i++) {
            id[i] = BASE32[(int) ((bits >>> (5 * i)) & 31)];
        }
        String keyId = new String(id);
        byte[] raw = new byte[SECRET_BYTES];
        random.nextBytes(raw);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        return new Generated(keyId, secret, prefix + keyId + "_" + secret, hash(secret));
    }

    /**
     * 严格解析密钥文本：必须完整匹配 {@code ^cdk_[a-z2-7]{12}_[A-Za-z0-9_-]{43}$}。
     *
     * @return 不匹配（含 null、JWT 文本、长度不对、带填充）时为空
     */
    public static Optional<Parsed> parse(String token) {
        return parse(token, TOKEN);
    }

    /** 严格解析平台密钥文本（{@code cdp_}，其余同 {@link #parse(String)}）；租户密钥文本返回空。 */
    public static Optional<Parsed> parsePlatform(String token) {
        return parse(token, PLATFORM_TOKEN);
    }

    private static Optional<Parsed> parse(String token, Pattern pattern) {
        if (token == null) {
            return Optional.empty();
        }
        Matcher m = pattern.matcher(token);
        return m.matches() ? Optional.of(new Parsed(m.group(1), m.group(2))) : Optional.empty();
    }

    /** {@code 小写 hex(SHA-256(secret UTF-8))}。 */
    public static String hash(String secret) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** secret 的哈希是否等于库中的哈希；常量时间比较，任一为 null 返回 false。 */
    public static boolean matches(String secret, String expectedHash) {
        if (secret == null || expectedHash == null) {
            return false;
        }
        return MessageDigest.isEqual(hash(secret).getBytes(StandardCharsets.US_ASCII),
                expectedHash.getBytes(StandardCharsets.US_ASCII));
    }

    /** 供日志使用的 keyId：截断到 16 个字符，控制字符换成 {@code _}；null 为空串。 */
    public static String safeKeyIdForLog(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.length() > LOG_KEY_ID_MAX ? raw.substring(0, LOG_KEY_ID_MAX) : raw;
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            out.append(Character.isISOControl(c) || Character.getType(c) == Character.LINE_SEPARATOR
                    || Character.getType(c) == Character.PARAGRAPH_SEPARATOR ? '_' : c);
        }
        return out.toString();
    }

    /** 界面上显示的前缀 {@code cdk_<keyId>_…}（不含秘密部分）。 */
    public static String displayPrefix(String keyId) {
        return PREFIX + keyId + "_…";
    }
}
