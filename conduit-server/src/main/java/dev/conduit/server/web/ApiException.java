package dev.conduit.server.web;

import org.springframework.http.HttpStatus;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 业务层抛出的、需要映射为特定 HTTP 状态码的异常，由 {@link GlobalExceptionHandler} 转成 problem+json。
 * <p>
 * 国际化 A：异常只携带稳定错误码 {@link #code()}、目录键 {@link #messageKey()}（{@code error.<CODE>} 或
 * {@code error.<CODE>.<变体>}）与参数 {@link #args()}，不携带文字；返回给调用方的 {@code detail} 由
 * {@link ErrorMessages} 按请求语言从目录 {@code i18n/messages_*.properties} 生成。参数只放原始值（数字、Key、编码、
 * 用户录入的名称、标识符），需要翻译的片段写进目录句子或拆成变体。
 * <p>
 * 迁移期间保留旧的「中文 detail」工厂 {@code legacy…}（已标 {@link Deprecated}）：detail 在任何语言下原样返回，
 * 没有码时由处理器补状态默认码；全部抛出点迁完后删除。
 */
public class ApiException extends RuntimeException {

    /** ProblemDetail 的标准字段与错误码键，不允许被附加属性覆盖。 */
    private static final Set<String> RESERVED_KEYS = Set.of("type", "title", "status", "detail", "instance", "code");
    private static final Object[] NO_ARGS = new Object[0];

    private final HttpStatus status;
    /** 稳定错误码；只有不带码的旧工厂创建时为 null。 */
    private final String code;
    /** 目录键；旧工厂创建时为 null。 */
    private final String messageKey;
    private final Object[] args;
    /** 旧工厂传入的现成文字（迁移期）；新工厂为 null。 */
    private final String legacyDetail;
    /** 多条校验说明（{@link #badRequestJoined}）：detail 为各条按请求语言解析后以分号连接；其他工厂为空。 */
    private List<LocalizedMessage> joined = List.of();
    /** 附加到 ProblemDetail 的额外属性（如冲突时的当前版本号），按加入顺序。 */
    private final Map<String, Object> properties = new LinkedHashMap<>();

    private ApiException(HttpStatus status, String code, String messageKey, Object[] args, String legacyDetail) {
        super(legacyDetail != null ? legacyDetail : describe(code, messageKey, args));
        this.status = Objects.requireNonNull(status, "status");
        this.code = code;
        this.messageKey = messageKey;
        this.args = args == null ? NO_ARGS : args.clone();
        this.legacyDetail = legacyDetail;
    }

    /** 供日志的异常信息：码、键与参数，不含本地化文字。 */
    private static String describe(String code, String key, Object[] args) {
        return args == null || args.length == 0 ? code + " " + key : code + " " + key + " " + Arrays.toString(args);
    }

    private static String requireCode(String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("错误码不能为空");
        }
        return code;
    }

    /** 目录键：变体为 null 时为 {@code error.<CODE>}，否则 {@code error.<CODE>.<变体>}。 */
    private static String keyOf(String code, String variant) {
        return variant == null ? "error." + code : "error." + code + "." + variant;
    }

    /** 按状态与错误码创建，目录键为 {@code error.<CODE>}。 */
    public static ApiException of(HttpStatus status, String code) {
        return of(status, code, null);
    }

    /**
     * 按状态、错误码、变体与参数创建。
     *
     * @param variant 同码多句时的变体（小驼峰英文）；为 null 时目录键为 {@code error.<CODE>}
     * @param args    目录句子中的 {@code {0}}、{@code {1}}… 参数，只放原始值
     */
    public static ApiException of(HttpStatus status, String code, String variant, Object... args) {
        requireCode(code);
        return new ApiException(status, code, keyOf(code, variant), args, null);
    }

    /**
     * 换状态与码、沿用原异常的目录键、参数与附加属性（迁移期的旧文字也沿用），供「按另一个码重抛」的场景。
     */
    public static ApiException recode(ApiException source, HttpStatus status, String code) {
        requireCode(code);
        ApiException e = new ApiException(status, code, source.messageKey, source.args, source.legacyDetail);
        e.properties.putAll(source.properties);
        e.joined = source.joined;
        return e;
    }

    /** 400。 */
    public static ApiException badRequest(String code) {
        return of(HttpStatus.BAD_REQUEST, code);
    }

    /** 400，带变体与参数。 */
    public static ApiException badRequest(String code, String variant, Object... args) {
        return of(HttpStatus.BAD_REQUEST, code, variant, args);
    }

    /**
     * 400，detail 由多条校验说明组成：各条按请求语言解析后用分号连接（中文「；」，英文「; 」）。用于一次返回全部字段错误
     * （属性、服务定义校验）；说明是目录键 + 原始参数，不是文字。
     *
     * @param messages 至少一条
     */
    public static ApiException badRequestJoined(String code, List<LocalizedMessage> messages) {
        requireCode(code);
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("校验说明不能为空");
        }
        String keys = messages.stream().map(m -> m.key() + " " + m.args()).collect(java.util.stream.Collectors.joining("; "));
        ApiException e = new ApiException(HttpStatus.BAD_REQUEST, code, "error." + code, new Object[] {keys}, null);
        e.joined = List.copyOf(messages);
        return e;
    }

    /** 404。 */
    public static ApiException notFound(String code) {
        return of(HttpStatus.NOT_FOUND, code);
    }

    /** 404，带变体与参数。 */
    public static ApiException notFound(String code, String variant, Object... args) {
        return of(HttpStatus.NOT_FOUND, code, variant, args);
    }

    /** 409。 */
    public static ApiException conflict(String code) {
        return of(HttpStatus.CONFLICT, code);
    }

    /** 409，带变体与参数。 */
    public static ApiException conflict(String code, String variant, Object... args) {
        return of(HttpStatus.CONFLICT, code, variant, args);
    }

    /** 403。 */
    public static ApiException forbidden(String code) {
        return of(HttpStatus.FORBIDDEN, code);
    }

    /** 403，带变体与参数。 */
    public static ApiException forbidden(String code, String variant, Object... args) {
        return of(HttpStatus.FORBIDDEN, code, variant, args);
    }

    /** 401。 */
    public static ApiException unauthorized(String code) {
        return of(HttpStatus.UNAUTHORIZED, code);
    }

    /** 401，带变体与参数。 */
    public static ApiException unauthorized(String code, String variant, Object... args) {
        return of(HttpStatus.UNAUTHORIZED, code, variant, args);
    }

    /** 503：依赖的组件当前不可用，调用方稍后重试可能成功。 */
    public static ApiException unavailable(String code) {
        return of(HttpStatus.SERVICE_UNAVAILABLE, code);
    }

    /** 503，带变体与参数。 */
    public static ApiException unavailable(String code, String variant, Object... args) {
        return of(HttpStatus.SERVICE_UNAVAILABLE, code, variant, args);
    }

    /** 迁移期：带现成文字、不带码（处理器补状态默认码）。 */
    @Deprecated
    public static ApiException legacy(HttpStatus status, String detail) {
        return new ApiException(status, null, null, null, detail);
    }

    /** 迁移期：带现成文字与稳定错误码。 */
    @Deprecated
    public static ApiException legacy(HttpStatus status, String detail, String code) {
        return new ApiException(status, code, null, null, detail);
    }

    /** 迁移期：400 + 现成文字。 */
    @Deprecated
    public static ApiException legacyBadRequest(String detail) {
        return legacy(HttpStatus.BAD_REQUEST, detail);
    }

    /** 迁移期：401 + 现成文字。 */
    @Deprecated
    public static ApiException legacyUnauthorized(String detail) {
        return legacy(HttpStatus.UNAUTHORIZED, detail);
    }

    /** 迁移期：404 + 现成文字。 */
    @Deprecated
    public static ApiException legacyNotFound(String detail) {
        return legacy(HttpStatus.NOT_FOUND, detail);
    }

    /** 迁移期：409 + 现成文字。 */
    @Deprecated
    public static ApiException legacyConflict(String detail) {
        return legacy(HttpStatus.CONFLICT, detail);
    }

    /** 迁移期：503 + 现成文字。 */
    @Deprecated
    public static ApiException legacyUnavailable(String detail) {
        return legacy(HttpStatus.SERVICE_UNAVAILABLE, detail);
    }

    public HttpStatus status() {
        return status;
    }

    /**
     * 稳定错误码。经 {@link #of} 系列工厂创建的异常恒非空；迁移期只有不带码的 {@code legacy…} 返回 null
     * （处理器写 problem 时补状态默认码；保留 null 是为了不改变按「有无码」分支的现有逻辑，迁完后恒非空）。
     */
    public String code() {
        return code;
    }

    /** 目录键 {@code error.<CODE>[.<变体>]}；迁移期的 {@code legacy…} 为 null。 */
    public String messageKey() {
        return messageKey;
    }

    /** 目录参数（拷贝）；没有时为空数组。 */
    public Object[] args() {
        return args.clone();
    }

    /** {@link #badRequestJoined} 的各条说明；其他为空列表。 */
    public List<LocalizedMessage> joinedMessages() {
        return joined;
    }

    /** 迁移期旧工厂传入的现成文字；新工厂为 null。 */
    public String legacyDetail() {
        return legacyDetail;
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
}
