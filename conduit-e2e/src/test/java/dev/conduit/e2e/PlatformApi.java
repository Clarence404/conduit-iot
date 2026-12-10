package dev.conduit.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * 以平台管理员身份调用规则运行时的平台接口（V0.5-A）：状态总览、流条数翻倍、设备自检计数。
 * 每个实例登录一次（令牌 15 分钟），调用方按需新建；所连的 server 由构造参数给出（应取一个存活的实例）。
 */
final class PlatformApi {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 一次 HTTP 调用的状态码与响应体。 */
    record Response(int status, JsonNode body) {
    }

    private final URI base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String token;

    /**
     * 登录平台管理员。
     *
     * @throws IllegalStateException 登录失败
     */
    PlatformApi(URI base, String username, String password) {
        this.base = base;
        Response login = send("POST", "/api/v1/auth/login", Map.of("username", username, "password", password), null);
        if (login.status() != 200) {
            throw new IllegalStateException("platform admin login returned " + login.status() + ": " + login.body());
        }
        this.token = login.body().path("accessToken").asText();
    }

    /** {@code GET /api/v1/platform/rules-runtime}：布局、各流（持有者、积压）与存活实例。 */
    JsonNode status() {
        Response r = send("GET", "/api/v1/platform/rules-runtime", null, token);
        if (r.status() != 200) {
            throw new IllegalStateException("rules-runtime status returned " + r.status() + ": " + r.body());
        }
        return r.body();
    }

    /** {@code POST /api/v1/platform/bus/layout {"streams": n}}；返回原始状态码与响应体，由调用方判断（409 时可重试）。 */
    Response scale(int streams) {
        return send("POST", "/api/v1/platform/bus/layout", Map.of("streams", streams), token);
    }

    /**
     * 设备自检计数（取自存档）。
     *
     * @return 该设备还没有计数时为空
     * @throws IllegalStateException 404 以外的非 200
     */
    Optional<JsonNode> counter(String deviceKey) {
        Response r = send("GET", "/api/v1/platform/rules-runtime/devices/"
                + URLEncoder.encode(deviceKey, StandardCharsets.UTF_8) + "/counter", null, token);
        if (r.status() == 404) {
            return Optional.empty();
        }
        if (r.status() != 200) {
            throw new IllegalStateException("counter of " + deviceKey + " returned " + r.status() + ": " + r.body());
        }
        return Optional.of(r.body());
    }

    private Response send(String method, String path, Object body, String bearer) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
            if (bearer != null) {
                request.header("Authorization", "Bearer " + bearer);
            }
            HttpResponse<String> response = http.send(request.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String text = response.body();
            return new Response(response.statusCode(),
                    text == null || text.isBlank() ? JSON.createObjectNode() : JSON.readTree(text));
        } catch (IOException e) {
            throw new IllegalStateException(method + " " + path + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
