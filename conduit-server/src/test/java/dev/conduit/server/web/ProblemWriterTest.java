package dev.conduit.server.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** 过滤器层 problem 写出：按 Accept-Language 取目录文字、恒带 code、内容类型带 UTF-8。 */
class ProblemWriterTest {

    private final ProblemWriter writer = TestErrorMessages.problemWriter();

    private static JsonNode body(MockHttpServletResponse res) throws Exception {
        return new ObjectMapper().readTree(res.getContentAsString(StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequest request(String acceptLanguage) {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/devices");
        if (acceptLanguage != null) {
            req.addHeader("Accept-Language", acceptLanguage);
        }
        return req;
    }

    @Test
    void writesLocalizedProblem() throws Exception {
        MockHttpServletResponse en = new MockHttpServletResponse();
        writer.write(request("en-US"), en, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        assertThat(en.getStatus()).isEqualTo(401);
        assertThat(en.getContentType()).startsWith("application/problem+json");
        assertThat(en.getCharacterEncoding()).isEqualToIgnoringCase("UTF-8");
        JsonNode problem = body(en);
        assertThat(problem.path("code").asText()).isEqualTo("UNAUTHENTICATED");
        assertThat(problem.path("detail").asText()).isEqualTo("Not authenticated or session expired");
        assertThat(problem.path("status").asInt()).isEqualTo(401);

        MockHttpServletResponse zh = new MockHttpServletResponse();
        writer.write(request(null), zh, HttpStatus.FORBIDDEN, "PASSWORD_CHANGE_REQUIRED");
        assertThat(zh.getStatus()).isEqualTo(403);
        assertThat(body(zh).path("detail").asText()).isEqualTo("请先修改密码");
        assertThat(body(zh).path("code").asText()).isEqualTo("PASSWORD_CHANGE_REQUIRED");

        MockHttpServletResponse variant = new MockHttpServletResponse();
        writer.write(request("en"), variant, HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "paramMissing", "page");
        assertThat(body(variant).path("detail").asText()).isEqualTo("Missing parameter page");
    }

    @Test
    void writesApiException() throws Exception {
        ApiException e = ApiException.conflict("CONFLICT", "duplicate").with("version", 3);
        MockHttpServletResponse en = new MockHttpServletResponse();
        writer.write(request("en"), en, e);
        assertThat(en.getStatus()).isEqualTo(409);
        JsonNode problem = body(en);
        assertThat(problem.path("code").asText()).isEqualTo("CONFLICT");
        assertThat(problem.path("detail").asText()).isEqualTo("Resource already exists");
        assertThat(problem.path("version").asInt()).isEqualTo(3);

        // 迁移期旧文字：任何语言原样，补状态默认码
        @SuppressWarnings("deprecation")
        ApiException legacy = ApiException.legacy(HttpStatus.NOT_FOUND, "资源不存在");
        MockHttpServletResponse old = new MockHttpServletResponse();
        writer.write(request("en"), old, legacy);
        assertThat(old.getStatus()).isEqualTo(404);
        assertThat(body(old).path("detail").asText()).isEqualTo("资源不存在");
        assertThat(body(old).path("code").asText()).isEqualTo("NOT_FOUND");
    }
}
