package dev.conduit.server.web;

import java.util.Arrays;
import java.util.List;

/**
 * 批量校验失败：返回 400，ProblemDetail 带 errors:[{identifier, message}] 列出全部错误。国际化 A：{@code detail} 由
 * 错误码、变体与参数从错误目录生成，逐项 {@code message} 为 {@link LocalizedMessage}，序列化时按请求语言本地化。
 */
public class ItemErrorsException extends RuntimeException {

    /**
     * 一项错误。
     *
     * @param identifier 出错项的标识（无法定位到具体项时为 null）
     * @param message    可本地化的说明
     */
    public record ItemError(String identifier, LocalizedMessage message) {
    }

    private final String code;
    private final String variant;
    private final Object[] args;
    private final List<ItemError> errors;

    /**
     * @param code    错误码（目录键 {@code error.<CODE>[.<变体>]}）
     * @param variant 变体，可为 null
     * @param args    目录句子参数，只放原始值
     * @param errors  全部逐项错误
     */
    public ItemErrorsException(String code, String variant, Object[] args, List<ItemError> errors) {
        super(code + " error." + code + (variant == null ? "" : "." + variant)
                + (args == null || args.length == 0 ? "" : " " + Arrays.toString(args)));
        this.code = code;
        this.variant = variant;
        this.args = args == null ? new Object[0] : args.clone();
        this.errors = List.copyOf(errors);
    }

    public String code() {
        return code;
    }

    public String variant() {
        return variant;
    }

    public Object[] args() {
        return args.clone();
    }

    public List<ItemError> errors() {
        return errors;
    }
}
