package dev.conduit.server.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.SpringHandlerInstantiator;

import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/** 序列化器两种创建方式：经 Spring 的按请求语言输出；不经 Spring 的（内容协商时被试探）能创建、原样输出。 */
class StoredTextSerializerTest {

    record View(@JsonSerialize(using = StoredTextSerializer.class) String reason, String note) {
    }

    private static final View VIEW = new View("设备已停用", "设备已停用");

    @AfterEach
    void reset() {
        LocaleContextHolder.resetLocaleContext();
    }

    @Test
    void springMapperLocalizes() throws Exception {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(Texts.class, TestErrorMessages::texts);
            context.refresh();
            ObjectMapper mapper = Jackson2ObjectMapperBuilder.json()
                    .handlerInstantiator(new SpringHandlerInstantiator(context.getAutowireCapableBeanFactory())).build();
            LocaleContextHolder.setLocale(Locale.ENGLISH);
            assertThat(mapper.writeValueAsString(VIEW)).isEqualTo("{\"reason\":\"Device disabled\",\"note\":\"设备已停用\"}");
            LocaleContextHolder.setLocale(Locale.SIMPLIFIED_CHINESE);
            assertThat(mapper.writeValueAsString(VIEW)).contains("\"reason\":\"设备已停用\"");
        }
    }

    @Test
    void plainMapperCanSerializeAsIs() throws Exception {
        assertThat(new ObjectMapper().writeValueAsString(VIEW)).contains("\"reason\":\"设备已停用\"");
    }
}
