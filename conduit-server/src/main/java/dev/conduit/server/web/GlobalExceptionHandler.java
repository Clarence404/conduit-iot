package dev.conduit.server.web;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.context.i18n.LocaleContextHolder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * REST 接口的统一异常处理：把业务异常、Spring MVC 自带错误与数据库约束冲突转换为 RFC 7807 problem+json。
 * <p>
 * 国际化 A：每个错误都带 {@code code}，{@code detail} 由 {@link ErrorMessages} 按请求语言（{@link ConduitLocaleResolver}）
 * 从错误目录生成。参数校验、请求体不可读、缺参数与参数类型不符统一为 400 {@code INVALID_REQUEST}（带字段 {@code path}）；
 * 其余 Spring MVC 标准异常补状态默认码并换成目录文字；未预期的异常兜底为 500 {@code INTERNAL_ERROR}（不暴露异常文本）。
 * 全部响应的内容类型为 {@code application/problem+json;charset=UTF-8}。
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String INVALID_REQUEST = "INVALID_REQUEST";
    /** 全部错误响应的内容类型 */
    static final MediaType PROBLEM_JSON = new MediaType("application", "problem+json", StandardCharsets.UTF_8);

    private final ErrorMessages messages;

    public GlobalExceptionHandler(ErrorMessages messages) {
        this.messages = messages;
    }

    /** 业务异常：按异常自带的状态、码与参数生成 problem，附加属性逐项写入。 */
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> handleApi(ApiException e, Locale locale) {
        return respond(e.status(), messages.problem(e, locale));
    }

    /** 批量校验失败：400，detail 按码与参数取目录文字，并在 problem 的 errors 属性中列出逐项错误（说明序列化时本地化）。 */
    @ExceptionHandler(ItemErrorsException.class)
    ResponseEntity<ProblemDetail> handleItemErrors(ItemErrorsException e, Locale locale) {
        ProblemDetail problem = messages.problem(HttpStatus.BAD_REQUEST, e.code(), e.variant(), e.args(), locale);
        problem.setProperty("errors", e.errors());
        return respond(HttpStatus.BAD_REQUEST, problem);
    }

    /** 总线布局切换被拒绝（并发竞争下 Redis 脚本的判定）：流条数不合法 400，其余 409，错误码写入 code。 */
    @ExceptionHandler(dev.conduit.common.bus.LayoutConflictException.class)
    ResponseEntity<ProblemDetail> handleLayoutConflict(dev.conduit.common.bus.LayoutConflictException e, Locale locale) {
        return handleApi(dev.conduit.server.rules.runtime.RulesRuntimeService.conflict(e), locale);
    }

    /** 设备批量导入的 CSV 有行错误：400 IMPORT_INVALID（参数为错误数），ProblemDetail 带 errors:[{row, column, message}]。 */
    @ExceptionHandler(dev.conduit.server.device.imports.ImportInvalidException.class)
    ResponseEntity<ProblemDetail> handleImportInvalid(dev.conduit.server.device.imports.ImportInvalidException e,
                                                      Locale locale) {
        ProblemDetail problem = messages.problem(HttpStatus.BAD_REQUEST,
                dev.conduit.server.device.imports.ImportInvalidException.CODE, null,
                new Object[] {e.errors().size()}, locale);
        problem.setProperty("errors", e.errors());
        return respond(HttpStatus.BAD_REQUEST, problem);
    }

    /**
     * 上传超过 Spring multipart 上限（文件 65 MB、请求 66 MB，比固件包业务上限 64 MiB 大一档；CSV 导入的 1 MiB
     * 业务上限由导入接口自己判断）：400 FILE_TOO_LARGE。保证超限时由 server 返回本地化错误，而不是容器层的 413。
     * 基类已把该异常纳入标准处理（默认 413），这里覆盖它的处理方法而不是再注册一个处理器（会与基类的映射冲突）。
     */
    @Override
    protected ResponseEntity<Object> handleMaxUploadSizeExceededException(MaxUploadSizeExceededException ex,
                                                                          HttpHeaders headers, HttpStatusCode status,
                                                                          WebRequest request) {
        return respond(HttpStatus.BAD_REQUEST,
                messages.problem(HttpStatus.BAD_REQUEST, "FILE_TOO_LARGE", "multipart", null, locale()));
    }

    /** 请求体 Bean Validation 失败：400 INVALID_REQUEST，取第一个字段错误，path 为字段名。 */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        FieldError field = ex.getBindingResult().getFieldError();
        if (field != null) {
            return invalidField(field.getField(), field.getDefaultMessage());
        }
        ObjectError global = ex.getBindingResult().getGlobalError();
        String path = global != null ? global.getObjectName() : ex.getParameter().getParameterName();
        return invalidField(path, global != null ? global.getDefaultMessage() : null);
    }

    /**
     * 方法参数校验失败（Spring 内建的方法校验）：400 INVALID_REQUEST，取第一个参数结果，path 为参数名；
     * 没有任何参数结果（理论上不出现）时退回 400 BAD_REQUEST。
     */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
                                                                            HttpHeaders headers,
                                                                            HttpStatusCode status,
                                                                            WebRequest request) {
        var results = ex.getParameterValidationResults();
        if (results.isEmpty()) {
            return badRequest();
        }
        var result = results.get(0);
        String message = result.getResolvableErrors().stream()
                .map(org.springframework.context.MessageSourceResolvable::getDefaultMessage)
                .filter(m -> m != null)
                .findFirst().orElse(null);
        return invalidField(result.getMethodParameter().getParameterName(), message);
    }

    /**
     * 带 {@code @Validated} 的控制器由 AOP 做方法校验，失败抛 {@link ConstraintViolationException}：
     * 同样 400 INVALID_REQUEST，path 为最后一段属性名（参数名）；没有任何违规项时退回 400 BAD_REQUEST。
     */
    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<Object> handleConstraintViolation(ConstraintViolationException ex) {
        ConstraintViolation<?> v = ex.getConstraintViolations() == null ? null
                : ex.getConstraintViolations().stream().findFirst().orElse(null);
        if (v == null) {
            return badRequest();
        }
        String name = null;
        for (Path.Node node : v.getPropertyPath()) {
            name = node.getName();
        }
        return invalidField(name, v.getMessage());
    }

    /**
     * 请求体不可读：JSON 能解析但某字段类型不符时 path 为字段路径（以 {@code .} 连接）、变体 fieldType；
     * 其余（非 JSON、空请求体等）变体 bodyUnreadable。
     */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
                                                                  HttpHeaders headers, HttpStatusCode status,
                                                                  WebRequest request) {
        Throwable cause = ex.getCause();
        if (cause instanceof MismatchedInputException mismatch && !mismatch.getPath().isEmpty()) {
            String path = mismatch.getPath().stream()
                    .map(GlobalExceptionHandler::segment)
                    .collect(Collectors.joining("."));
            return invalid(path, "fieldType", path);
        }
        return invalid(null, "bodyUnreadable");
    }

    private static String segment(JsonMappingException.Reference ref) {
        return ref.getFieldName() != null ? ref.getFieldName() : String.valueOf(ref.getIndex());
    }

    /** 缺少必填查询参数：400 INVALID_REQUEST，变体 paramMissing。 */
    @Override
    protected ResponseEntity<Object> handleMissingServletRequestParameter(MissingServletRequestParameterException ex,
                                                                          HttpHeaders headers, HttpStatusCode status,
                                                                          WebRequest request) {
        return invalid(ex.getParameterName(), "paramMissing", ex.getParameterName());
    }

    /** 参数值无法转换为目标类型：400 INVALID_REQUEST，变体 paramType。 */
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(TypeMismatchException ex, HttpHeaders headers,
                                                        HttpStatusCode status, WebRequest request) {
        String name = ex instanceof MethodArgumentTypeMismatchException m ? m.getName() : ex.getPropertyName();
        return invalid(name, "paramType", name);
    }

    /**
     * 其余 Spring MVC 标准异常（405、未映射路径 404、415 等）：基类生成 problem 后，没有 code 的补状态默认码，
     * detail 换成目录文字（原为英文的固定说明）。
     */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
                                                             HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (response == null || !(response.getBody() instanceof ProblemDetail problem)) {
            return response;
        }
        if (problem.getProperties() == null || !problem.getProperties().containsKey("code")) {
            HttpStatus status = HttpStatus.resolve(response.getStatusCode().value());
            if (status != null) {
                ProblemDetail localized = messages.problem(status, ErrorMessages.defaultCode(status), null, null, locale());
                problem.setDetail(localized.getDetail());
                problem.setProperty("code", localized.getProperties().get("code"));
            }
        }
        // 保留基类写入的头（如 405 的 Allow），只把内容类型定为带 charset 的 problem+json
        HttpHeaders out = new HttpHeaders();
        out.putAll(response.getHeaders());
        out.setContentType(PROBLEM_JSON);
        return new ResponseEntity<>(problem, out, response.getStatusCode());
    }

    /** 数据库完整性约束冲突（如外键被引用）：409 CONFLICT，不向客户端暴露底层 SQL 错误。 */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ProblemDetail> handleIntegrity(DataIntegrityViolationException e, Locale locale) {
        return respond(HttpStatus.CONFLICT,
                messages.problem(HttpStatus.CONFLICT, "CONFLICT", "integrity", null, locale));
    }

    /** 唯一键冲突：409 CONFLICT「资源已存在」。DuplicateKeyException 是 DataIntegrityViolationException 的子类，匹配更具体的处理器。 */
    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<ProblemDetail> handleDuplicate(DuplicateKeyException e, Locale locale) {
        return respond(HttpStatus.CONFLICT,
                messages.problem(HttpStatus.CONFLICT, "CONFLICT", "duplicate", null, locale));
    }

    /**
     * 兜底：未预期的异常 500 INTERNAL_ERROR，记 ERROR，不向客户端暴露异常文本。
     * Spring Security 的认证 / 授权异常原样重抛（交给安全过滤器链处理，避免把 401 / 403 变成 500）；
     * 流式写出中途放弃（实现 {@link StreamAbortedException} 的导出 / 报表下载 / OTA 下载异常，抛出方已记 ERROR）
     * 不论响应是否已提交都原样重抛、不再记日志，由容器断开连接或返回 500；其他异常在响应已提交时也原样重抛，
     * 避免在已写出的内容后追加 JSON。
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handleUnexpected(Exception e, Locale locale, HttpServletResponse response)
            throws Exception {
        if (e instanceof AuthenticationException || e instanceof AccessDeniedException
                || e instanceof StreamAbortedException || (response != null && response.isCommitted())) {
            throw e;
        }
        log.error("Unhandled exception", e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR,
                messages.problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", null, null, locale));
    }

    /** 400 BAD_REQUEST（通用「请求不合法」）。 */
    private ResponseEntity<Object> badRequest() {
        return respond(HttpStatus.BAD_REQUEST,
                messages.problem(HttpStatus.BAD_REQUEST, ErrorMessages.defaultCode(HttpStatus.BAD_REQUEST), null, null,
                        locale()));
    }

    private ResponseEntity<Object> invalidField(String path, String message) {
        return invalid(path, "field", path, message == null ? "" : message);
    }

    private ResponseEntity<Object> invalid(String path, String variant, Object... args) {
        ProblemDetail problem = messages.problem(HttpStatus.BAD_REQUEST, INVALID_REQUEST, variant, args, locale());
        if (path != null) {
            problem.setProperty("path", path);
        }
        return respond(HttpStatus.BAD_REQUEST, problem);
    }

    /**
     * 统一的错误响应：内容类型显式定为 {@code application/problem+json;charset=UTF-8}（与过滤器层 {@link ProblemWriter} 相同）。
     * 不显式设置时 Spring MVC 按 Accept 协商出不带 charset 的 {@code application/problem+json}，客户端 Accept 为
     * {@code text/csv} 等时还可能协商失败；预设内容类型后不再协商。
     */
    private static <T> ResponseEntity<T> respond(HttpStatusCode status, T body) {
        return ResponseEntity.status(status).contentType(PROBLEM_JSON).body(body);
    }

    /** 当前请求语言：DispatcherServlet 按 {@link ConduitLocaleResolver} 设置。 */
    private static Locale locale() {
        return LocaleContextHolder.getLocale();
    }
}
