package dev.conduit.simulator;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** HTTP 上报的演示设备：成功才删、失败留到下次合并发送、休眠时只采不发。 */
class ReportFleetTest {

    private HttpServer server;
    private volatile int status = 200;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> auth = new CopyOnWriteArrayList<>();
    private ReportFleet fleet;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/device-data", e -> {
            bodies.add(new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            auth.add(e.getRequestHeaders().getFirst("Authorization"));
            e.sendResponseHeaders(status, -1);
            e.close();
        });
        server.start();
        fleet = ReportFleet.http("http://127.0.0.1:" + server.getAddress().getPort(), 3);
    }

    @AfterEach
    void stop() {
        fleet.close();
        server.stop(0);
    }

    private static ReportFleet.Device device(boolean sleeper) {
        return new ReportFleet.Device(new SimulatedDevice(new DeviceCredentials("pk", "dev-1", "s"),
                PayloadFormat.STANDARD, (ts, seconds) -> Map.of("t", ts)), sleeper);
    }

    @Test
    void keepsUnsentReadingsAndSendsThemTogether() {
        ReportFleet.Device d = device(false);
        status = 503;
        for (int i = 1; i <= 4; i++) {
            fleet.tick(d, i);
        }
        assertThat(d.pending).hasSize(3);
        status = 200;
        bodies.clear();
        fleet.tick(d, 5);
        assertThat(d.pending).isEmpty();
        assertThat(bodies).singleElement().satisfies(b -> assertThat(b).startsWith("[{")
                .contains("\"t\":3", "\"t\":4", "\"t\":5").doesNotContain("\"t\":2"));
        assertThat(auth.getFirst()).isEqualTo("Basic ZGV2LTE6cw==");
    }

    @Test
    void sleepingDeviceReportsEverythingAfterWaking() {
        ReportFleet.Device d = device(true);
        fleet.tick(d, 15 * 60_000L);
        assertThat(bodies).isEmpty();
        fleet.tick(d, 20 * 60_000L);
        assertThat(bodies).hasSize(1);
        assertThat(d.pending).isEmpty();
    }

    @Test
    void dropsWhatThePlatformCannotRead() {
        ReportFleet.Device d = device(false);
        status = 400;
        fleet.tick(d, 1);
        assertThat(d.pending).isEmpty();
        assertThat(bodies.getFirst()).startsWith("{");
    }
}
