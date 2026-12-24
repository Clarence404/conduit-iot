package dev.conduit.server.web;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;

/**
 * 视图里存库的系统中文按请求语言输出（国际化 B）：标在视图字段上（{@code @JsonSerialize(using = …)}），字段仍是 {@code String}、
 * JSON 形状不变，服务内部（导出、报表）拿到的是原文、按各自的语言处理。由 Spring 的 HandlerInstantiator 注入 {@link Texts}。
 * <p>Spring MVC 协商内容类型时会让每个转换器都试探一次视图能否序列化，其中有不经 Spring 创建的 ObjectMapper（如 YAML）：它们用无参构造，
 * 原样输出；没有无参构造则每次请求都记 WARN。
 */
public class StoredTextSerializer extends StdSerializer<String> {

    private final transient Texts texts;

    /** 不经 Spring 创建时：没有取文字工具，原样输出。 */
    public StoredTextSerializer() {
        this(null);
    }

    @Autowired
    public StoredTextSerializer(Texts texts) {
        super(String.class);
        this.texts = texts;
    }

    @Override
    public void serialize(String value, JsonGenerator gen, SerializerProvider provider) throws IOException {
        gen.writeString(texts == null ? value : texts.current().stored(value));
    }
}
