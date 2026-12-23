package dev.conduit.server.web;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Locale;

/**
 * Jackson 模块（国际化 A）：把 {@link LocalizedMessage} 序列化为按 {@code LocaleContextHolder.getLocale()}（MVC 请求内即
 * {@link ConduitLocaleResolver} 解析的语言）从目录解析出的字符串；缺键时输出键名（并由 {@link ErrorMessages} 记 WARN）。
 * 作为 Bean 由 Spring Boot 自动注册进应用的 {@code ObjectMapper}。
 */
@Component
public class LocalizedMessageModule extends SimpleModule {

    public LocalizedMessageModule(ErrorMessages messages) {
        super("ConduitLocalizedMessage");
        addSerializer(LocalizedMessage.class, new Serializer(messages));
    }

    /** 解析为当前语言文字的序列化器。 */
    private static final class Serializer extends StdSerializer<LocalizedMessage> {

        private final transient ErrorMessages messages;

        Serializer(ErrorMessages messages) {
            super(LocalizedMessage.class);
            this.messages = messages;
        }

        @Override
        public void serialize(LocalizedMessage value, JsonGenerator gen, SerializerProvider provider)
                throws IOException {
            // 只支持 zh-CN 与 en：请求之外（如未设置语言上下文时取到的 JVM 缺省语言）一律按同一规则归一
            Locale locale = ConduitLocaleResolver.EN.getLanguage().equals(LocaleContextHolder.getLocale().getLanguage())
                    ? ConduitLocaleResolver.EN : ConduitLocaleResolver.ZH_CN;
            gen.writeString(messages.resolve(value.key(), value.key(), value.args().toArray(), locale));
        }
    }
}
