package dev.conduit.server.auth;

import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;

import java.util.regex.Pattern;

/**
 * 用户邮箱规则（V0.5-B spec 5.3）：去掉首尾空白，空白视为清除；最长 254 个字符，格式与规则另填邮箱一致
 * （一个 @、域名含点、不含空白与 {@code , ; < >}）；不要求唯一，保留原大小写。
 */
public final class EmailPolicy {

    static final int MAX_LENGTH = 254;
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@,;<>]+@[^\\s@,;<>]+\\.[^\\s@,;<>]+$");

    private EmailPolicy() {
    }

    /**
     * 规范化邮箱。
     *
     * @return 去掉首尾空白后的地址；null 或空白返回 null（清除）
     * @throws ApiException 400 {@code INVALID_EMAIL}：格式不对或超过 254 个字符
     */
    public static String normalize(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        String v = email.strip();
        if (v.length() > MAX_LENGTH || !EMAIL.matcher(v).matches()) {
            throw ApiException.legacy(HttpStatus.BAD_REQUEST, "邮箱格式不正确", "INVALID_EMAIL");
        }
        return v;
    }
}
