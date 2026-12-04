package dev.conduit.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 模拟器 OTA 固件升级对真实 EMQX 的集成测试（V0.4-C spec 8）：测试扮演平台，经 MQTT 下发升级通知、用本地 HTTP 服务提供固件。
 * 往返：连上即 inform 初始版本 → 订阅 down/ota → 经改写后的地址下载 → DOWNLOADING / VERIFYING / INSTALLING → 断开重启
 * → 重连后 inform 新版本，上报继续；演示失败的设备在 INSTALLING 之后报 FAILED code=3，版本不变。
 */
@Testcontainers
class OtaSimulatorIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DASHBOARD_PASSWORD = "it-dashboard-pass";
    private static final String OBSERVER_PASSWORD = "it-observer-pass";
    private static final String DEVICE_PASSWORD = "it-device-pass";
    private static final String TOKEN = "it-download-token";
    private static final String USERS = "/api/v5/authentication/password_based:built_in_database/users";

    @Container
    static final GenericContainer<?> EMQX =
            new GenericContainer<>(DockerImageName.parse("emqx/emqx:5.10.5"))
                    .withExposedPorts(1883, 18083)
                    .withEnv("EMQX_AUTHENTICATION__1__MECHANISM", "password_based")
                    .withEnv("EMQX_AUTHENTICATION__1__BACKEND", "built_in_database")
                    .withEnv("EMQX_AUTHENTICATION__1__USER_ID_TYPE", "username")
                    .withEnv("EMQX_DASHBOARD__DEFAULT_USERNAME", "admin")
                    .withEnv("EMQX_DASHBOARD__DEFAULT_PASSWORD", DASHBOARD_PASSWORD)
                    .withCopyToContainer(MountableFile.forClasspathResource("emqx/acl.conf"),
                            "/opt/emqx/etc/acl.conf")
                    .waitingFor(Wait.forLogMessage(".*is running now.*", 1))
                    .withStartupTimeout(Duration.ofMinutes(2));

    private static String token;

    // ---- EMQX REST（经 curl 在容器内调用本机 18083，同 CredentialSimulatorIT） ----

    private static String[] curl(String method, String path, String bearer, Object body) throws Exception {
        List<String> command = new java.util.ArrayList<>(List.of("curl", "-s", "-S", "-X", method,
                "-H", "Content-Type: application/json", "-w", "\n%{http_code}"));
        if (bearer != null) {
            command.addAll(List.of("-H", "Authorization: Bearer " + bearer));
        }
        if (body != null) {
            command.addAll(List.of("-d", JSON.writeValueAsString(body)));
        }
        command.add("http://127.0.0.1:18083" + path);
        org.testcontainers.containers.Container.ExecResult result = EMQX.execInContainer(command.toArray(String[]::new));
        String out = result.getStdout();
        int split = out.lastIndexOf('\n');
        if (split < 0) {
            throw new IllegalStateException("curl produced no status: " + out + result.getStderr());
        }
        return new String[]{out.substring(split + 1).trim(), out.substring(0, split)};
    }

    private static JsonNode api(String method, String path, Object body) throws Exception {
        if (token == null) {
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(2)).ignoreExceptions()
                    .untilAsserted(() -> {
                        String[] r = curl("POST", "/api/v5/login", null,
                                Map.of("username", "admin", "password", DASHBOARD_PASSWORD));
                        assertThat(r[0]).as("dashboard login: %s", r[1]).isEqualTo("200");
                        token = JSON.readTree(r[1]).get("token").asText();
                    });
        }
        String[] r = curl(method, path, token, body);
        if ("404".equals(r[0])) {
            return null;
        }
        assertThat(r[0]).as("%s %s: %s", method, path, r[1]).startsWith("2");
        return r[1].isBlank() ? JSON.createObjectNode() : JSON.readTree(r[1]);
    }

    private static void createBrokerUser(String user, String password) throws Exception {
        api("POST", USERS, Map.of("user_id", user, "password", password));
    }

    /** 设备此刻在 broker 上的连接时刻；未连接为空。 */
    private static Optional<String> connectedAt(String clientId) throws Exception {
        JsonNode client = api("GET", "/api/v5/clients/" + clientId, null);
        if (client == null || !client.path("connected").asBoolean(false)) {
            return Optional.empty();
        }
        return Optional.of(client.path("connected_at").asText());
    }

    // ---- 平台一侧（测试扮演） ----

    private static Mqtt5BlockingClient observer(String id, String deviceKey, List<JsonNode> ota, AtomicInteger reports)
            throws Exception {
        createBrokerUser("obs-" + id, OBSERVER_PASSWORD);
        Mqtt5BlockingClient client = MqttClient.builder().useMqttVersion5().identifier("obs-" + id)
                .serverHost(EMQX.getHost()).serverPort(EMQX.getMappedPort(1883))
                .simpleAuth().username("obs-" + id).password(OBSERVER_PASSWORD.getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth().buildBlocking();
        client.connect();
        client.toAsync().subscribeWith().topicFilter("conduit/pk/" + deviceKey + "/up/ota")
                .qos(MqttQos.AT_LEAST_ONCE).callback(p -> {
                    try {
                        ota.add(JSON.readTree(p.getPayloadAsBytes()));
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                }).send().join();
        client.toAsync().subscribeWith().topicFilter("conduit/pk/" + deviceKey + "/up/property")
                .qos(MqttQos.AT_LEAST_ONCE).callback(p -> reports.incrementAndGet()).send().join();
        return client;
    }

    /** 下发一条升级通知；url 用设备访问不到的平台对外地址，靠模拟器的地址改写走到本地 HTTP 服务。 */
    private static void publishUpgrade(Mqtt5BlockingClient client, String deviceKey, String id, String version,
                                       byte[] firmware) {
        long now = System.currentTimeMillis();
        ObjectNode n = JSON.createObjectNode().put("id", id).put("version", version)
                .put("url", "https://platform.invalid:8443" + FirmwareServer.PATH + id).put("token", TOKEN)
                .put("size", firmware.length).put("sha256", FirmwareServer.sha256(firmware));
        n.putNull("sign");
        n.putNull("signAlg");
        n.put("ts", now).put("expiresAt", now + 600_000);
        client.publishWith().topic("conduit/pk/" + deviceKey + "/down/ota").qos(MqttQos.AT_LEAST_ONCE)
                .payload(n.toString().getBytes(StandardCharsets.UTF_8)).send();
    }

    private static Thread start(DeviceSimulator simulator, String deviceKey, boolean failsInstall) {
        SimulatedDevice device = new SimulatedDevice(new DeviceCredentials("pk", deviceKey, DEVICE_PASSWORD),
                PayloadFormat.STANDARD, (ts, s) -> new java.util.LinkedHashMap<>(Map.of("flow", 1.0)), "光伏逆变器",
                new DeviceOverrides(100.0), false, false, failsInstall);
        Thread t = new Thread(() -> {
            try {
                simulator.runDevices(List.of(device));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "ota-it-simulator");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static boolean hasInform(List<JsonNode> ota, String version) {
        return ota.stream().anyMatch(n -> "inform".equals(n.path("method").asText())
                && version.equals(n.path("version").asText()));
    }

    private static List<String> steps(List<JsonNode> ota, String id) {
        return ota.stream().filter(n -> "progress".equals(n.path("method").asText()) && id.equals(n.path("id").asText()))
                .map(n -> n.path("step").asText()).toList();
    }

    private static byte[] firmware() {
        byte[] data = new byte[300_000];
        new Random(11).nextBytes(data);
        return data;
    }

    @Test
    void upgradeRoundTripRestartsAndInformsTheNewVersion() throws Exception {
        List<JsonNode> ota = new CopyOnWriteArrayList<>();
        AtomicInteger reports = new AtomicInteger();
        byte[] data = firmware();
        createBrokerUser("ota-1", DEVICE_PASSWORD);
        Mqtt5BlockingClient observer = observer("1", "ota-1", ota, reports);
        try (FirmwareServer server = new FirmwareServer(data, TOKEN)) {
            Thread sim = start(new DeviceSimulator(EMQX.getHost(), EMQX.getMappedPort(1883), Duration.ofSeconds(1), 0)
                    .withOta("1.0.0", server.base()), "ota-1", false);
            try {
                await().atMost(Duration.ofSeconds(20)).until(() -> hasInform(ota, "1.0.0") && reports.get() > 0);
                String before = connectedAt("ota-1").orElseThrow();

                publishUpgrade(observer, "ota-1", "u-it-1", "1.1.0", data);

                await().atMost(Duration.ofSeconds(30)).until(() -> hasInform(ota, "1.1.0"));
                assertThat(steps(ota, "u-it-1")).containsExactly("DOWNLOADING", "DOWNLOADING", "DOWNLOADING",
                        "DOWNLOADING", "VERIFYING", "INSTALLING");
                assertThat(server.ranges).hasSize(1);
                // 重启：断开后重连，重连后的 inform 才报新版本
                assertThat(connectedAt("ota-1")).hasValueSatisfying(at -> assertThat(at).isNotEqualTo(before));
                int afterRestart = reports.get();
                await().atMost(Duration.ofSeconds(20)).until(() -> reports.get() > afterRestart + 1);

                // 同一 id 重发不重复执行
                publishUpgrade(observer, "ota-1", "u-it-1", "1.1.0", data);
                Thread.sleep(3_000);
                assertThat(server.ranges).hasSize(1);
            } finally {
                sim.interrupt();
                observer.disconnect();
            }
        }
    }

    @Test
    void failingDeviceReportsNoStorageAndKeepsItsVersion() throws Exception {
        List<JsonNode> ota = new CopyOnWriteArrayList<>();
        AtomicInteger reports = new AtomicInteger();
        byte[] data = firmware();
        createBrokerUser("ota-2", DEVICE_PASSWORD);
        Mqtt5BlockingClient observer = observer("2", "ota-2", ota, reports);
        try (FirmwareServer server = new FirmwareServer(data, TOKEN)) {
            Thread sim = start(new DeviceSimulator(EMQX.getHost(), EMQX.getMappedPort(1883), Duration.ofSeconds(1), 0)
                    .withOta("1.0.0", server.base()), "ota-2", true);
            try {
                await().atMost(Duration.ofSeconds(20)).until(() -> hasInform(ota, "1.0.0") && reports.get() > 0);
                String before = connectedAt("ota-2").orElseThrow();

                publishUpgrade(observer, "ota-2", "u-it-2", "1.1.0", data);

                await().atMost(Duration.ofSeconds(30)).until(() -> steps(ota, "u-it-2").contains("FAILED"));
                JsonNode failed = ota.stream().filter(n -> "FAILED".equals(n.path("step").asText())).findFirst()
                        .orElseThrow();
                assertThat(failed.path("code").asInt()).isEqualTo(3);
                assertThat(failed.path("message").asText()).isEqualTo("存储空间不足");
                assertThat(steps(ota, "u-it-2")).endsWith("INSTALLING", "FAILED");
                // 不重启、不报新版本
                Thread.sleep(OTA_RESTART_GRACE_MILLIS);
                assertThat(hasInform(ota, "1.1.0")).isFalse();
                assertThat(connectedAt("ota-2")).hasValue(before);
            } finally {
                sim.interrupt();
                observer.disconnect();
            }
        }
    }

    /** 成功路径从 INSTALLING 到重连约 5 秒；多等一些确认失败的设备没有重启。 */
    private static final long OTA_RESTART_GRACE_MILLIS = DeviceSimulator.OTA_INSTALL_MILLIS
            + DeviceSimulator.OTA_RESTART_MILLIS + 2_000;
}
