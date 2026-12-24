package dev.conduit.server.web;

import dev.conduit.server.config.I18nConfig;
import org.springframework.context.MessageSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.time.Clock;

/** 测试用：按正式目录装配 {@link ErrorMessages} 与 {@link GlobalExceptionHandler}，供不启动 Spring 上下文的单测使用。 */
public final class TestErrorMessages {

    private TestErrorMessages() {
    }

    /** 正式目录（与生产相同的 MessageSource 配置）。 */
    public static MessageSource catalog() {
        return new I18nConfig().messageSource();
    }

    /** 基于正式目录的 {@link ErrorMessages}。 */
    public static ErrorMessages create() {
        return new ErrorMessages(catalog(), Clock.systemUTC());
    }

    /** 基于正式目录的 {@link Texts}。 */
    public static Texts texts() {
        return new Texts(create());
    }

    /** 中文取文字工具。 */
    public static Localized zh() {
        return texts().of("zh-CN");
    }

    /** 英文取文字工具。 */
    public static Localized en() {
        return texts().of("en");
    }

    /** 业务异常在中文下返回给调用方的 detail。 */
    public static String zh(ApiException e) {
        return create().problem(e, ConduitLocaleResolver.ZH_CN).getDetail();
    }

    /** 行 / 逐项说明的中文文字。 */
    public static String zh(LocalizedMessage m) {
        return create().resolve(m.key(), m.key(), m.args().toArray(), ConduitLocaleResolver.ZH_CN);
    }

    /** 基于正式目录的异常处理器。 */
    public static GlobalExceptionHandler handler() {
        return new GlobalExceptionHandler(create());
    }

    /** 基于正式目录、与应用相同 Jackson 配置（含 ProblemDetail 混入）的过滤器层 problem 写出器。 */
    public static ProblemWriter problemWriter() {
        return new ProblemWriter(Jackson2ObjectMapperBuilder.json().build(), create(), new ConduitLocaleResolver());
    }
}
