package dev.conduit.simulator;

import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * {@link GatewayFleet} 的启动韧性（V0.4-D 终审）：某台网关按重试策略仍连不上时只记 WARN 并跳过，
 * 不从 start 抛出、不拖垮整个模拟器（直连设备与其他网关照常运行）。
 */
class GatewayFleetTest {

    /** 取一个当前没有监听的本机端口（连接会被拒绝）。 */
    private static int closedPort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void unreachableGatewayIsSkippedInsteadOfThrowing() throws Exception {
        ConnectRetry once = new ConnectRetry(1, Duration.ZERO, d -> { });
        SimulatedGateway g1 = new SimulatedGateway(new DeviceCredentials("gpk", "gw-a", "secret"), false, List.of());
        SimulatedGateway g2 = new SimulatedGateway(new DeviceCredentials("gpk", "gw-b", "secret"), true, List.of());
        try (GatewayFleet fleet = new GatewayFleet("127.0.0.1", closedPort(), Duration.ofSeconds(5), 10, once)) {
            assertThatCode(() -> fleet.start(List.of(g1, g2))).doesNotThrowAnyException();
            assertThat(fleet.startedCount()).isZero();
            assertThat(fleet.skippedKeys()).containsExactly("gw-a", "gw-b");
        }
    }
}
