package dev.conduit.server.config;

import dev.conduit.server.web.ConduitLocaleResolver;
import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.servlet.LocaleResolver;

import java.nio.charset.StandardCharsets;

/**
 * 国际化 A 的服务端装配：错误目录 {@code i18n/messages_zh_CN.properties} / {@code messages_en.properties}、
 * 按 Accept-Language 的语言解析，以及让 Bean Validation 的 {@code {validation.xxx}} 消息走同一目录。
 */
@Configuration(proxyBeanMethods = false)
public class I18nConfig {

    /**
     * 错误目录。不回落到系统语言（否则英文缺键时会取到部署主机语言的文字）、没有缺省语言，
     * 始终按 MessageFormat 处理（目录中的单引号一律写成 {@code ''}）。
     */
    @Bean
    public ResourceBundleMessageSource messageSource() {
        ResourceBundleMessageSource source = new ResourceBundleMessageSource();
        source.setBasename("i18n/messages");
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        source.setAlwaysUseMessageFormat(true);
        return source;
    }

    /** Bean Validation：注解上的 {@code {validation.xxx}} 从错误目录取文字，按当前请求语言插值。 */
    @Bean
    public LocalValidatorFactoryBean defaultValidator(MessageSource messageSource) {
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.setValidationMessageSource(messageSource);
        return validator;
    }

    /** 请求语言解析，Bean 名必须为 {@code localeResolver}（DispatcherServlet 按名查找）。 */
    @Bean
    public LocaleResolver localeResolver() {
        return new ConduitLocaleResolver();
    }
}
