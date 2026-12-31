package dev.conduit.simulator;

import dev.conduit.collector.config.OpcUaConfig.Security;
import dev.conduit.collector.config.OpcUaConfig.Server;
import dev.conduit.collector.opcua.ClientIdentity;
import dev.conduit.collector.opcua.OpcUaConnection;
import dev.conduit.collector.opcua.OpcUaException;
import dev.conduit.collector.poll.ReadError;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** 模拟的泵房 PLC 按 V44 演示点表读得通；加密的连接在信任证书前读不了。 */
class OpcUaPumpsTest {

    @TempDir
    Path dir;

    @Test
    void matchesTheDemoPointTable() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        ClientIdentity identity = ClientIdentity.loadOrCreate(dir, "gw");
        String url = "opc.tcp://127.0.0.1:" + port;
        try (OpcUaPumps plc = new OpcUaPumps(port)) {
            plc.start();
            List<String> nodes = Stream.of("Press", "Flow", "Vibration", "Run")
                    .map(n -> "nsu=" + OpcUaPumps.NAMESPACE + ";s=Pump01." + n).toList();
            try (OpcUaConnection plain = new OpcUaConnection(new Server(1, url, Security.NONE, null, null), identity, Map.of())) {
                assertThat(plain.read(nodes)).allSatisfy(v -> {
                    assertThat(v.getStatusCode().isGood()).isTrue();
                    assertThat(v.getValue().getValue()).isNotNull();
                });
            }
            try (OpcUaConnection secure = new OpcUaConnection(new Server(2, url, Security.SIGN_AND_ENCRYPT, null, null), identity, Map.of())) {
                assertThat(catchThrowableOfType(OpcUaException.class, () -> secure.read(nodes)).reason())
                        .isEqualTo(ReadError.SERVER_CERT_UNTRUSTED);
            }
        }
    }

    @Test
    void onlyThePumpsSensorFailsNow() {
        long quarter = 16 * 60_000L;
        assertThat(OpcUaPumps.sensorFailed(2, quarter)).isTrue();
        assertThat(OpcUaPumps.sensorFailed(2, 0)).isFalse();
        assertThat(OpcUaPumps.sensorFailed(1, quarter)).isFalse();
    }
}
