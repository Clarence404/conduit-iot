package dev.conduit.server.web;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * REST 接口的统一异常处理：把业务异常与数据库约束冲突转换为 RFC 7807 problem+json 响应；
 * 继承 ResponseEntityExceptionHandler，其余 Spring MVC 标准异常（如参数校验失败）沿用其默认映射。
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    /** 按异常自带的状态码与消息返回；异常带稳定错误码时写入 problem 的 code 属性，附加属性逐项写入。 */
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> handleApi(ApiException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(e.status(), e.getMessage());
        if (e.code() != null) {
            problem.setProperty("code", e.code());
        }
        e.properties().forEach(problem::setProperty);
        return ResponseEntity.status(e.status()).body(problem);
    }

    /** 批量校验失败：400，并在 problem 的 errors 属性中列出逐项错误。 */
    @ExceptionHandler(ItemErrorsException.class)
    ResponseEntity<ProblemDetail> handleItemErrors(ItemErrorsException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
        problem.setProperty("errors", e.errors());
        return ResponseEntity.badRequest().body(problem);
    }

    /** 总线布局切换被拒绝（并发竞争下 Redis 脚本的判定）：流条数不合法 400，其余 409，错误码写入 code。 */
    @ExceptionHandler(dev.conduit.common.bus.LayoutConflictException.class)
    ResponseEntity<ProblemDetail> handleLayoutConflict(dev.conduit.common.bus.LayoutConflictException e) {
        return handleApi(dev.conduit.server.rules.runtime.RulesRuntimeService.conflict(e));
    }

    /** 设备批量导入的 CSV 有行错误：400 IMPORT_INVALID，ProblemDetail 带 errors:[{row, column, message}]。 */
    @ExceptionHandler(dev.conduit.server.device.imports.ImportInvalidException.class)
    ResponseEntity<ProblemDetail> handleImportInvalid(dev.conduit.server.device.imports.ImportInvalidException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
        problem.setProperty("code", "IMPORT_INVALID");
        problem.setProperty("errors", e.errors());
        return ResponseEntity.badRequest().body(problem);
    }

    /**
     * 上传超过 Spring multipart 上限（文件 65 MB、请求 66 MB，比固件包业务上限 64 MiB 大一档；CSV 导入的 1 MiB
     * 业务上限由导入接口自己判断）：400 FILE_TOO_LARGE。保证超限时由 server 返回中文错误，而不是容器层的 413。
     * 基类已把该异常纳入标准处理（默认 413），这里覆盖它的处理方法而不是再注册一个处理器（会与基类的映射冲突）。
     */
    @Override
    protected ResponseEntity<Object> handleMaxUploadSizeExceededException(MaxUploadSizeExceededException ex,
                                                                          HttpHeaders headers, HttpStatusCode status,
                                                                          WebRequest request) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "上传文件过大：固件包不能超过 64 MiB，CSV 不能超过 1 MiB");
        problem.setProperty("code", "FILE_TOO_LARGE");
        return ResponseEntity.badRequest().body(problem);
    }

    /** 数据库完整性约束冲突（如外键被引用）：409，不向客户端暴露底层 SQL 错误。 */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ProblemDetail> handleIntegrity(DataIntegrityViolationException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "操作与现有数据冲突"));
    }

    /** 唯一键冲突：409「资源已存在」。DuplicateKeyException 是 DataIntegrityViolationException 的子类，匹配更具体的处理器。 */
    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<ProblemDetail> handleDuplicate(DuplicateKeyException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "资源已存在"));
    }
}
