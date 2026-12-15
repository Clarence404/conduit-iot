package dev.conduit.server.web;

import org.springframework.http.HttpStatus;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 业务层抛出的、需要映射为特定 HTTP 状态码的异常，由 {@link GlobalExceptionHandler} 转成 problem+json。
 * 优先使用 badRequest / unauthorized / notFound / conflict 工厂方法。
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    /** 附加到 ProblemDetail 的额外属性（如冲突时的当前版本号），按加入顺序。 */
    private final Map<String, Object> properties = new LinkedHashMap<>();
    /** ProblemDetail 的标准字段与错误码键，不允许被附加属性覆盖。 */
    private static final java.util.Set<String> RESERVED_KEYS =
            java.util.Set.of("type", "title", "status", "detail", "instance", "code");

    public ApiException(HttpStatus status, String detail) {
        this(status, detail, null);
    }

    /**
     * 带稳定错误码的异常：code 会写入 ProblemDetail 的 code 属性，供前端按码区分处理，
     * 而不是匹配可能变动的中文提示。
     */
    public ApiException(HttpStatus status, String detail, String code) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    /** 稳定错误码；没有时返回 null。 */
    public String code() {
        return code;
    }

    /**
     * 附加一项属性，由 {@link GlobalExceptionHandler} 原样写进 ProblemDetail（如 {@code with("version", 3)}）。
     * 键不得为保留字段 {@code type}、{@code title}、{@code status}、{@code detail}、{@code instance}、
     * {@code code}（否则抛 {@link IllegalArgumentException}）；值须可被 JSON 序列化，且不得含密钥等敏感数据。
     *
     * @return 本异常，便于链式调用
     * @throws IllegalArgumentException 键为保留字段
     */
    public ApiException with(String key, Object value) {
        if (RESERVED_KEYS.contains(key)) {
            throw new IllegalArgumentException("保留的属性键: " + key);
        }
        properties.put(key, value);
        return this;
    }

    /** 附加属性（只读视图）；没有时为空。 */
    public Map<String, Object> properties() {
        return Collections.unmodifiableMap(properties);
    }

    public static ApiException badRequest(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, detail);
    }

    public static ApiException unauthorized(String detail) {
        return new ApiException(HttpStatus.UNAUTHORIZED, detail);
    }

    public static ApiException notFound(String detail) {
        return new ApiException(HttpStatus.NOT_FOUND, detail);
    }

    public static ApiException conflict(String detail) {
        return new ApiException(HttpStatus.CONFLICT, detail);
    }

    /** 依赖的组件当前不可用；调用方稍后重试可能成功。 */
    public static ApiException unavailable(String detail) {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, detail);
    }
}
