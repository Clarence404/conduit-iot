package dev.conduit.transport.monitor;

import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

/**
 * 构造访问 EMQX 管理接口的 HTTP 客户端：API key/secret 的 Basic 认证、固定超时。密钥只在这里拼装，不得出现在日志中。
 */
public final class EmqxRest {

    /** 连接与读超时：会话楔死时 REST 可能挂起，没有超时会让单线程的调用方永久阻塞。 */
    static final Duration TIMEOUT = Duration.ofSeconds(5);

    private EmqxRest() {
    }

    /** 按会话监控的地址与密钥构造客户端。 */
    public static RestClient client(SessionMonitorProperties props) {
        String credentials = Base64.getEncoder().encodeToString(
                (props.apiKey() + ":" + props.apiSecret()).getBytes(StandardCharsets.UTF_8));
        JdkClientHttpRequestFactory http = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(TIMEOUT).build());
        http.setReadTimeout(TIMEOUT);
        return RestClient.builder()
                .requestFactory(http)
                .baseUrl(props.baseUrl())
                .defaultHeader("Authorization", "Basic " + credentials)
                .build();
    }
}
