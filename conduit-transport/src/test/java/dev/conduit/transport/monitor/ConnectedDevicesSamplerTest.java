package dev.conduit.transport.monitor;

import com.sun.net.httpserver.HttpServer;
import dev.conduit.common.presence.ConnectedDevices;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** 连接名单的读取（V0.8-D）：翻页取全、去掉平台自己的连接；取不全时整轮放弃；不负责的实例不取。 */
class ConnectedDevicesSamplerTest {

    private final ConnectedDevices store = mock(ConnectedDevices.class);
    private final List<String> requests = new ArrayList<>();
    private HttpServer server;
    private String nodeStatus = "running";
    private int secondPageStatus = 200;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String uri = ex.getRequestURI().toString();
            requests.add(uri);
            int status = 200;
            String body;
            if (uri.startsWith("/api/v5/nodes")) {
                body = "[{\"node\":\"emqx@a\",\"node_status\":\"running\"},{\"node\":\"emqx@b\",\"node_status\":\"" + nodeStatus + "\"}]";
            } else if (uri.contains("page=1")) {
                body = "{\"data\":[{\"clientid\":\"dk1\"},{\"clientid\":\"conduit-transport-3\"}],\"meta\":{\"hasnext\":true}}";
            } else {
                status = secondPageStatus;
                body = "{\"data\":[{\"clientid\":\"dk2\"}],\"meta\":{\"hasnext\":false}}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void run(boolean responsible) {
        SessionMonitorProperties props = new SessionMonitorProperties(true,
                "http://127.0.0.1:" + server.getAddress().getPort(), "k", "s", Duration.ofSeconds(30), 6,
                DataSize.ofMegabytes(256));
        new ConnectedDevicesSampler(EmqxRest.client(props), store, () -> responsible, Clock.systemUTC()).run();
    }

    @Test
    void readsAllPagesWithoutPlatformConnections() {
        run(true);
        verify(store).publish(anyLong(), eq(List.of("dk1", "dk2")), any());
        assertThat(requests).hasSize(3);
    }

    @Test
    void abandonsTheRoundWhenAnythingIsMissing() {
        secondPageStatus = 500;
        run(true);
        secondPageStatus = 200;
        nodeStatus = "stopped";
        run(true);
        verifyNoInteractions(store);
    }

    @Test
    void onlyTheResponsibleInstanceAsks() {
        run(false);
        assertThat(requests).isEmpty();
        verifyNoInteractions(store);
    }
}
