package dev.conduit.server.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.LocaleResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 过滤器层的 problem+json 写出（国际化 A）：Spring Security 入口点与拒绝处理、改密码闸门、权限网关、API 密钥过滤器
 * 不经过 MVC 异常处理器，统一经这里按请求语言（{@link LocaleResolver}，即 {@link ConduitLocaleResolver}）从错误目录取
 * {@code detail}，{@code code} 恒写入。过滤器运行在 DispatcherServlet 之前，{@code LocaleContextHolder} 尚未设置，
 * 因此直接按请求解析语言。内容类型 {@code application/problem+json; charset=UTF-8}。
 */
@Component
public class ProblemWriter {

    private static final String CONTENT_TYPE = "application/problem+json";

    private final ObjectMapper objectMapper;
    private final ErrorMessages messages;
    private final LocaleResolver localeResolver;

    public ProblemWriter(ObjectMapper objectMapper, ErrorMessages messages, LocaleResolver localeResolver) {
        this.objectMapper = objectMapper;
        this.messages = messages;
        this.localeResolver = localeResolver;
    }

    /** 按状态与码写出，目录键 {@code error.<CODE>}。 */
    public void write(HttpServletRequest req, HttpServletResponse res, HttpStatus status, String code)
            throws IOException {
        write(req, res, status, code, null);
    }

    /**
     * 按状态、码、变体与参数写出。
     *
     * @param variant 同码多句时的变体，为 null 时目录键为 {@code error.<CODE>}
     * @param args    目录句子参数，只放原始值
     */
    public void write(HttpServletRequest req, HttpServletResponse res, HttpStatus status, String code,
                      String variant, Object... args) throws IOException {
        send(res, status, messages.problem(status, code, variant, args, locale(req)));
    }

    /** 写出业务异常：状态、码、参数与附加属性同 MVC 层（迁移期旧文字原样、补状态默认码）。 */
    public void write(HttpServletRequest req, HttpServletResponse res, ApiException e) throws IOException {
        send(res, e.status(), messages.problem(e, locale(req)));
    }

    private Locale locale(HttpServletRequest req) {
        return localeResolver.resolveLocale(req);
    }

    private void send(HttpServletResponse res, HttpStatus status, ProblemDetail problem) throws IOException {
        res.setStatus(status.value());
        res.setContentType(CONTENT_TYPE);
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        objectMapper.writeValue(res.getOutputStream(), problem);
    }
}
