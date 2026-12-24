package dev.conduit.server.web;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import java.io.IOException;

/**
 * Servlet 容器转发到 {@code /error} 的错误（国际化 B）：容器自己拒绝的请求、过滤器里意外抛出的异常等，不经
 * {@link GlobalExceptionHandler}。取代 Spring Boot 的 {@code BasicErrorController}，同样返回带 {@code code}、按请求语言的
 * problem+json；只用状态码，不输出异常类型、消息与路径。
 */
@Controller
public class ProblemErrorController implements ErrorController {

    private final ProblemWriter problems;

    public ProblemErrorController(ProblemWriter problems) {
        this.problems = problems;
    }

    /**
     * 响应已提交（CSV 导出、固件下载写到一半出错）时什么也不写：容器仍会转发到这里，写了就会接在文件内容后面，
     * 并让分块响应正常收尾，客户端把残缺的文件当成下载成功；不写则由容器中断连接。
     * <p>其余按转发时的状态码写 problem；直接访问本地址（没有转发属性）为 404，状态码不认识时为 500。
     */
    @RequestMapping("${server.error.path:${error.path:/error}}")
    public void error(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        Object attribute = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        HttpStatus status = attribute instanceof Integer code ? HttpStatus.resolve(code) : HttpStatus.NOT_FOUND;
        if (status == null || !status.isError()) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        problems.write(request, response, status, ErrorMessages.defaultCode(status));
    }
}
