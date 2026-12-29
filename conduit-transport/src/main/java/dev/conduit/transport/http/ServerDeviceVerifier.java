package dev.conduit.transport.http;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/** 经 server 的内部接口 {@code POST /internal/device/auth} 校验设备密钥，带内部令牌。请求与响应都不写日志。 */
public class ServerDeviceVerifier implements DeviceVerifier {

    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    private final RestClient client;

    public ServerDeviceVerifier(HttpUplinkProperties props) {
        JdkClientHttpRequestFactory http = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(TIMEOUT).build());
        http.setReadTimeout(TIMEOUT);
        this.client = RestClient.builder().requestFactory(http).baseUrl(props.serverUrl())
                .defaultHeader("X-Conduit-Internal-Token", props.internalToken()).build();
    }

    @Override
    public Optional<String> verify(String deviceKey, String secret) {
        JsonNode body = client.post().uri("/internal/device/auth").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("deviceKey", deviceKey, "secret", secret)).retrieve().body(JsonNode.class);
        if (body == null || !body.has("result")) {
            throw new IllegalStateException("Unexpected reply from the device auth endpoint");
        }
        return "allow".equals(body.path("result").asText())
                ? Optional.of(body.path("productKey").asText()) : Optional.empty();
    }
}
