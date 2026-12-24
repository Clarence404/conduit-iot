package dev.conduit.server.web;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;

import java.io.IOException;

/**
 * 视图里存库的系统中文按请求语言输出（国际化 B）：标在视图字段上（{@code @JsonSerialize(using = …)}），字段仍是 {@code String}、
 * JSON 形状不变，服务内部（导出、报表）拿到的是原文、按各自的语言处理。由 Spring 的 HandlerInstantiator 注入 {@link Texts}。
 */
public class StoredTextSerializer extends StdSerializer<String> {

    private final transient Texts texts;

    public StoredTextSerializer(Texts texts) {
        super(String.class);
        this.texts = texts;
    }

    @Override
    public void serialize(String value, JsonGenerator gen, SerializerProvider provider) throws IOException {
        gen.writeString(texts.current().stored(value));
    }
}
