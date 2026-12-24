package dev.conduit.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** Servlet 容器转发到 /error 的错误：带 code、按请求语言，不泄露异常信息；没有转发状态为 404，不认识的状态为 500。 */
class ProblemErrorControllerTest {

    private final ProblemErrorController controller = new ProblemErrorController(TestErrorMessages.problemWriter());

    private JsonNode error(Object status, String language) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/error");
        req.addHeader("Accept-Language", language);
        if (status != null) {
            req.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
            req.setAttribute(RequestDispatcher.ERROR_EXCEPTION, new IllegalStateException("secret detail"));
            req.setAttribute(RequestDispatcher.ERROR_MESSAGE, "secret detail");
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        controller.error(req, res);
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getContentType()).startsWith("application/problem+json");
        assertThat(body).doesNotContain("secret detail");
        JsonNode problem = new ObjectMapper().readTree(body);
        assertThat(problem.path("status").asInt()).isEqualTo(res.getStatus());
        return problem;
    }

    @Test
    void writesCodeAndLocalizedDetail() throws Exception {
        assertThat(error(500, "en").path("code").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(error(500, "en").path("detail").asText()).isNotBlank().doesNotContainPattern("[\\u4e00-\\u9fff]");
        assertThat(error(500, "zh-CN").path("detail").asText()).containsPattern("[\\u4e00-\\u9fff]");
        assertThat(error(404, "en").path("code").asText()).isEqualTo("NOT_FOUND");
    }

    @Test
    void missingOrUnknownStatus() throws Exception {
        assertThat(error(null, "en").path("status").asInt()).isEqualTo(404);
        assertThat(error(299, "en").path("status").asInt()).isEqualTo(500);
        assertThat(error(799, "en").path("status").asInt()).isEqualTo(500);
    }
}
