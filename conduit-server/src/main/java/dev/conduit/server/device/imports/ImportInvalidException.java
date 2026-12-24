package dev.conduit.server.device.imports;

import dev.conduit.server.device.imports.DeviceImportDtos.RowError;

import java.util.List;

/**
 * 批量导入提交时存在行错误：整批不创建，400 IMPORT_INVALID，ProblemDetail 带全部行错误（与预览一致）。
 * {@code detail} 由目录键 {@code error.IMPORT_INVALID}（参数为错误数）按请求语言生成。
 */
public class ImportInvalidException extends RuntimeException {

    /** 错误码，也是目录键 {@code error.IMPORT_INVALID}。 */
    public static final String CODE = "IMPORT_INVALID";

    private final List<RowError> errors;

    public ImportInvalidException(List<RowError> errors) {
        super(CODE + " error." + CODE + " [" + errors.size() + "]");
        this.errors = List.copyOf(errors);
    }

    /** 全部行错误。 */
    public List<RowError> errors() {
        return errors;
    }
}
