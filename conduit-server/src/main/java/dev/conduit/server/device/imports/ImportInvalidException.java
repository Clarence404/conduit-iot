package dev.conduit.server.device.imports;

import dev.conduit.server.device.imports.DeviceImportDtos.RowError;

import java.util.List;

/** 批量导入提交时存在行错误：整批不创建，400 IMPORT_INVALID，ProblemDetail 带全部行错误（与预览一致）。 */
public class ImportInvalidException extends RuntimeException {

    private final List<RowError> errors;

    public ImportInvalidException(List<RowError> errors) {
        super("CSV 中有 " + errors.size() + " 处错误，整批未导入，请修正后重新预览");
        this.errors = List.copyOf(errors);
    }

    /** 全部行错误。 */
    public List<RowError> errors() {
        return errors;
    }
}
