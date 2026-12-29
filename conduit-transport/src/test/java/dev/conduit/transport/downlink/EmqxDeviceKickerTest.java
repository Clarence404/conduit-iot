package dev.conduit.transport.downlink;

import com.sun.net.httpserver.HttpServer;
import dev.conduit.transport.monitor.SessionMonitorProperties;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 批量断开的请求格式：正文为 clientId 数组，不带 HTTP/2 升级头（EMQX 遇到会重置连接）；返回错误时抛出，由调用方重试。 */
class EmqxDeviceKickerTest {

    @Test
    void postsPlainHttp11AndReportsErrors() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        AtomicReference<Integer> status = new AtomicReference<>(204);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v5/clients/kickout/bulk", ex -> {
            seen.set(ex.getRequestMethod() + " upgrade=" + ex.getRequestHeaders().getFirst("Upgrade") + " "
                    + new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            ex.sendResponseHeaders(status.get(), -1);
            ex.close();
        });
        server.start();
        try {
            DeviceKicker kicker = new EmqxDeviceKicker(new SessionMonitorProperties(true,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "k", "s", Duration.ofSeconds(30), 6,
                    DataSize.ofMegabytes(256)));
            kicker.kick(List.of("dk1", "dk2"));
            assertThat(seen.get()).isEqualTo("POST upgrade=null [\"dk1\",\"dk2\"]");
            status.set(403);
            assertThatThrownBy(() -> kicker.kick(List.of("dk1"))).hasMessageContaining("403");
        } finally {
            server.stop(0);
        }
    }
}
