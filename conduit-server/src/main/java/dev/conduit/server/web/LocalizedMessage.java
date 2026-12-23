package dev.conduit.server.web;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 可本地化的说明（国际化 A）：批量导入行错误、物模型逐项错误等嵌在 200 / 400 响应体里的说明文字。只携带目录键
 * （{@code message.<区域>.<变体>}）与原始参数，JSON 序列化时由 {@link LocalizedMessageModule} 按当前请求语言
 * （{@code LocaleContextHolder}）解析为字符串，字段形状不变。
 *
 * @param key  目录键
 * @param args 目录句子参数（只放原始值；可含 null），不可变
 */
public record LocalizedMessage(String key, List<Object> args) {

    public LocalizedMessage {
        Objects.requireNonNull(key, "key");
        args = args == null ? List.of() : Collections.unmodifiableList(Arrays.asList(args.toArray()));
    }

    /** 按目录键与参数创建。 */
    public static LocalizedMessage of(String key, Object... args) {
        return new LocalizedMessage(key, args == null ? List.of() : Arrays.asList(args));
    }
}
