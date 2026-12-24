package dev.conduit.server.web;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 Tomcat 上分块响应写到一半出错（CSV 导出中途查询失败）：客户端必须看到连接中断，内容后面不得接 problem JSON。
 * MockMvc 不经容器的错误转发，测不出来。
 */
class ProblemErrorAbortTest {

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({ServletWebServerFactoryAutoConfiguration.class, DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class, ErrorMvcAutoConfiguration.class, JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class})
    @Import({ProblemErrorController.class, Broken.class})
    static class App {
        @Bean
        ProblemWriter problemWriter() {
            return TestErrorMessages.problemWriter();
        }
    }

    @RestController
    static class Broken {
        @GetMapping("/csv")
        void csv(HttpServletResponse response) throws IOException {
            response.setContentType("text/csv; charset=UTF-8");
            response.getOutputStream().write("a,b\r\n".getBytes(StandardCharsets.UTF_8));
            response.flushBuffer();
            throw new IllegalStateException("query failed");
        }

        @GetMapping("/early")
        void early() {
            throw new IllegalStateException("before any byte");
        }
    }

    @Test
    void midStreamFailureAbortsConnection() throws Exception {
        try (var context = (ServletWebServerApplicationContext) new SpringApplicationBuilder(App.class)
                .properties("server.port=0", "spring.config.name=none", "spring.main.banner-mode=off").run()) {
            String base = "http://localhost:" + context.getWebServer().getPort();
            HttpClient http = HttpClient.newHttpClient();
            HttpResponse<InputStream> res = http.send(HttpRequest.newBuilder(URI.create(base + "/csv"))
                    .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofInputStream());
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            try (InputStream in = res.body()) {
                assertThatThrownBy(() -> in.transferTo(received)).isInstanceOf(IOException.class);
            }
            assertThat("a,b\r\n").startsWith(received.toString(StandardCharsets.UTF_8));

            HttpResponse<String> early = http.send(HttpRequest.newBuilder(URI.create(base + "/early"))
                    .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(early.statusCode()).isEqualTo(500);
            assertThat(early.body()).contains("\"INTERNAL_ERROR\"").doesNotContain("before any byte");
        }
    }
}
