package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 模拟器的设备影子行为对真实 EMQX 的集成测试：上线发 get、按版本确认与拒绝、间歇设备重连后再发 get。 */
@Testcontainers
class ShadowSimulatorIT {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Container
    static final GenericContainer<?> EMQX =
            new GenericContainer<>(DockerImageName.parse("emqx/emqx:5.10.5"))
                    .withExposedPorts(1883)
                    .withCopyToContainer(MountableFile.forClasspathResource("emqx/acl.conf"),
                            "/opt/emqx/etc/acl.conf")
                    .waitingFor(Wait.forLogMessage(".*is running now.*", 1))
                    .withStartupTimeout(Duration.ofMinutes(2));

    private static Mqtt5BlockingClient observer(String id, String deviceKey, List<JsonNode> received) {
        Mqtt5BlockingClient client = MqttClient.builder().useMqttVersion5().identifier(id)
                .serverHost(EMQX.getHost()).serverPort(EMQX.getMappedPort(1883)).buildBlocking();
        client.connect();
        client.toAsync().subscribeWith().topicFilter("conduit/pk/" + deviceKey + "/up/shadow")
                .qos(MqttQos.AT_LEAST_ONCE)
                .callback(p -> {
                    try {
                        received.add(JSON.readTree(p.getPayloadAsBytes()));
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                }).send().join();
        return client;
    }

    private static Thread start(DeviceSimulator simulator, SimulatedDevice device) {
        Thread t = new Thread(() -> {
            try {
                simulator.runDevices(List.of(device));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "shadow-it-simulator");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static SimulatedDevice device(String key, boolean intermittent) {
        DeviceOverrides overrides = new DeviceOverrides(100.0);
        return new SimulatedDevice(new DeviceCredentials("pk", key, "secret"), PayloadFormat.STANDARD,
                (ts, s) -> new java.util.LinkedHashMap<>(java.util.Map.of("flow", 1.0)), "光伏逆变器", overrides,
                intermittent);
    }

    @Test
    void sendsGetOnConnectAndAcksOrRejectsByVersion() throws Exception {
        List<JsonNode> received = new CopyOnWriteArrayList<>();
        Mqtt5BlockingClient observer = observer("shadow-it-obs-1", "sh-1", received);
        Thread sim = start(new DeviceSimulator(EMQX.getHost(), EMQX.getMappedPort(1883), Duration.ofSeconds(1), 0),
                device("sh-1", false));
        try {
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                    assertThat(received).anyMatch(n -> "get".equals(n.path("method").asText())));

            publishDoc(observer, "sh-1", 3, "{\"powerLimit\":60}");
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(received).anyMatch(n -> "ack".equals(n.path("method").asText())
                            && n.path("version").asLong() == 3 && n.path("code").asInt() == 0));

            publishDoc(observer, "sh-1", 4, "{\"powerLimit\":9}");
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(received).anyMatch(n -> n.path("version").asLong() == 4
                            && n.path("code").asInt() == 3
                            && "powerLimit".equals(n.path("property").asText())
                            && "低于设备最小限值".equals(n.path("message").asText())));
        } finally {
            sim.interrupt();
            observer.disconnect();
        }
    }

    @Test
    void intermittentDeviceReconnectsAndSendsGetAgain() throws Exception {
        List<JsonNode> received = new CopyOnWriteArrayList<>();
        Mqtt5BlockingClient observer = observer("shadow-it-obs-2", "sh-2", received);
        // 作息：每 6 秒一个周期，前 3 秒在线、后 3 秒离线；每 200 毫秒对账
        DeviceSimulator simulator = new DeviceSimulator(EMQX.getHost(), EMQX.getMappedPort(1883),
                Duration.ofSeconds(1), 0).withIntermittent((key, now) -> Math.floorMod(now, 6000L) < 3000L, 200);
        Thread sim = start(simulator, device("sh-2", true));
        try {
            await().atMost(Duration.ofSeconds(40)).untilAsserted(() ->
                    assertThat(received.stream().filter(n -> "get".equals(n.path("method").asText())).count())
                            .isGreaterThanOrEqualTo(2));
        } finally {
            sim.interrupt();
            observer.disconnect();
        }
    }

    private static void publishDoc(Mqtt5BlockingClient client, String deviceKey, long version, String desired) {
        String doc = "{\"version\":%d,\"desired\":%s,\"ts\":1}".formatted(version, desired);
        client.publishWith().topic("conduit/pk/" + deviceKey + "/down/shadow").qos(MqttQos.AT_LEAST_ONCE)
                .payload(doc.getBytes(StandardCharsets.UTF_8)).send();
    }
}
