package dev.conduit.server.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.MessageSource;
import org.springframework.context.NoSuchMessageException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;

/**
 * 错误目录（国际化 A）：按错误码、目录键与参数从 {@code i18n/messages_*.properties} 生成当前语言的文字，
 * 并组装 problem+json。目录缺键时文字为码本身并记 WARN（同一码每小时最多一条），从不抛异常。
 */
@Component
public class ErrorMessages {

    private static final Logger log = LoggerFactory.getLogger(ErrorMessages.class);
    private static final long WARN_INTERVAL_MS = 3_600_000L;

    private final MessageSource messageSource;
    private final Clock clock;
    /** 每个码上一次记缺键 WARN 的时刻（毫秒）。 */
    private final ConcurrentMap<String, Long> lastMissingWarn = new ConcurrentHashMap<>();

    public ErrorMessages(MessageSource messageSource, Clock clock) {
        this.messageSource = messageSource;
        this.clock = clock;
    }

    /**
     * 解析目录文字。
     *
     * @param code   错误码（缺键时作为文字返回）
     * @param key    目录键
     * @param args   参数，先经 {@link #normalizeArgs} 规整
     * @param locale 语言
     * @return 本地化文字；缺键时为 code
     */
    public String resolve(String code, String key, Object[] args, Locale locale) {
        try {
            return messageSource.getMessage(key, normalizeArgs(args, locale), locale);
        } catch (NoSuchMessageException e) {
            warnMissing(code, key, locale);
            return code;
        }
    }

    private void warnMissing(String code, String key, Locale locale) {
        long now = clock.millis();
        boolean[] warn = {false};
        lastMissingWarn.compute(code, (k, last) -> {
            if (last == null || now - last >= WARN_INTERVAL_MS) {
                warn[0] = true;
                return now;
            }
            return last;
        });
        if (warn[0]) {
            log.warn("Error catalog has no text: code={} key={} locale={}", code, key, locale);
        }
    }

    /**
     * 规整参数：数字按 {@link String#valueOf} 输出（MessageFormat 默认会加千分位）；集合按语言连接
     * （中文「、」，英文「, 」）；其余原样。
     * <p>注意：{@code Double} / {@code Float} 经 {@link String#valueOf} 会写成 {@code 1.0}、{@code 1.0E10}（科学计数法），
     * {@code BigDecimal} 的 {@code toString} 也可能是科学计数法；需要特定小数位或普通写法的数值由调用方先格式化为字符串
     * （如 {@code BigDecimal.toPlainString()}）再传入。
     *
     * @return 新数组；入参为 null 时为空数组
     */
    public static Object[] normalizeArgs(Object[] args, Locale locale) {
        if (args == null) {
            return new Object[0];
        }
        String separator = ConduitLocaleResolver.EN.getLanguage().equals(locale == null ? null : locale.getLanguage())
                ? ", " : "、";
        Object[] out = new Object[args.length];
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a instanceof Number) {
                out[i] = String.valueOf(a);
            } else if (a instanceof Collection<?> c) {
                out[i] = c.stream().map(String::valueOf).collect(Collectors.joining(separator));
            } else {
                out[i] = a;
            }
        }
        return out;
    }

    /**
     * 业务异常转 problem：新工厂按目录生成 detail；迁移期 {@code legacy…} 的文字原样返回、没有码时补状态默认码。
     * 附加属性逐项写入；{@code code} 恒写入。
     */
    public ProblemDetail problem(ApiException e, Locale locale) {
        ProblemDetail problem;
        if (e.legacyDetail() != null) {
            problem = ProblemDetail.forStatusAndDetail(e.status(), e.legacyDetail());
            problem.setProperty("code", e.code() != null ? e.code() : defaultCode(e.status()));
        } else {
            problem = ProblemDetail.forStatusAndDetail(e.status(), e.joinedMessages().isEmpty()
                    ? resolve(e.code(), e.messageKey(), e.args(), locale)
                    : join(e.joinedMessages(), locale));
            problem.setProperty("code", e.code());
        }
        e.properties().forEach(problem::setProperty);
        return problem;
    }

    /** 多条校验说明逐条解析后连接：中文「；」，英文「; 」。 */
    private String join(List<LocalizedMessage> items, Locale locale) {
        String separator = ConduitLocaleResolver.EN.getLanguage().equals(locale == null ? null : locale.getLanguage())
                ? "; " : "；";
        return items.stream()
                .map(m -> resolve(m.key(), m.key(), m.args().toArray(), locale))
                .collect(Collectors.joining(separator));
    }

    /**
     * 按状态、码、变体与参数组装 problem。码以 {@code HTTP_} 开头（无专用默认码的状态）时用
     * {@code error.HTTP_ERROR}，参数为状态码。
     */
    public ProblemDetail problem(HttpStatus status, String code, String variant, Object[] args, Locale locale) {
        String key;
        Object[] effective = args;
        if (code.startsWith("HTTP_") && variant == null) {
            key = "error.HTTP_ERROR";
            effective = new Object[] {status.value()};
        } else {
            key = variant == null ? "error." + code : "error." + code + "." + variant;
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, resolve(code, key, effective, locale));
        problem.setProperty("code", code);
        return problem;
    }

    /**
     * 状态默认码：八个通用码加 405 / 406 / 413 / 415，其余为 {@code HTTP_<状态码>}。
     */
    public static String defaultCode(HttpStatusCode status) {
        return switch (status.value()) {
            case 400 -> "BAD_REQUEST";
            case 401 -> "UNAUTHENTICATED";
            case 403 -> "FORBIDDEN";
            case 404 -> "NOT_FOUND";
            case 405 -> "METHOD_NOT_ALLOWED";
            case 406 -> "NOT_ACCEPTABLE";
            case 409 -> "CONFLICT";
            case 413 -> "PAYLOAD_TOO_LARGE";
            case 415 -> "UNSUPPORTED_MEDIA_TYPE";
            case 429 -> "TOO_MANY_REQUESTS";
            case 500 -> "INTERNAL_ERROR";
            case 503 -> "SERVICE_UNAVAILABLE";
            default -> "HTTP_" + status.value();
        };
    }
}
