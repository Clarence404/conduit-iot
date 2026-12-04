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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * 模拟器在线轮换密钥对真实 EMQX 的集成测试。EMQX 用内置数据库口令鉴权（经 REST 管理用户），测试扮演平台下发加密报文：
 * 往返（订阅、解密、确认、改用新口令重连并继续上报），以及新口令被 broker 拒绝时回退旧口令、保持上报，
 * 之后按重试间隔再试新口令。
 */
@Testcontainers
class CredentialSimulatorIT {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DASHBOARD_PASSWORD = "it-dashboard-pass";
    private static final String OBSERVER_PASSWORD = "it-observer-pass";
    private static final String SALT = "00112233445566778899aabbccddeeff";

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

    // ---- EMQX REST（经 curl 在容器内调用本机 18083，不依赖测试机到容器的网络可达） ----

    /** 在容器内调用 EMQX 管理接口，返回 {状态码, 响应体}。 */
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
            // 容器日志出现 running 时 dashboard 的 HTTP 监听可能还没就绪：重试登录直到成功
            String[] last = new String[1];
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(2)).ignoreExceptions()
                    .untilAsserted(() -> {
                        String[] r = curl("POST", "/api/v5/login", null,
                                Map.of("username", "admin", "password", DASHBOARD_PASSWORD));
                        last[0] = r[0] + " " + r[1];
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

    private static final String USERS = "/api/v5/authentication/password_based:built_in_database/users";

    private static void setBrokerPassword(String user, String password, boolean create) throws Exception {
        if (create) {
            api("POST", USERS, Map.of("user_id", user, "password", password));
        } else {
            api("PUT", USERS + "/" + user, Map.of("password", password));
        }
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

    private static Mqtt5BlockingClient observer(String id, String deviceKey, List<JsonNode> acks,
                                                AtomicInteger reports) throws Exception {
        setBrokerPassword("obs-" + id, OBSERVER_PASSWORD, true);
        Mqtt5BlockingClient client = MqttClient.builder().useMqttVersion5().identifier("obs-" + id)
                .serverHost(EMQX.getHost()).serverPort(EMQX.getMappedPort(1883))
                .simpleAuth().username("obs-" + id).password(OBSERVER_PASSWORD.getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth().buildBlocking();
        client.connect();
        client.toAsync().subscribeWith().topicFilter("conduit/pk/" + deviceKey + "/up/credential")
                .qos(MqttQos.AT_LEAST_ONCE).callback(p -> {
                    try {
                        acks.add(JSON.readTree(p.getPayloadAsBytes()));
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                }).send().join();
        client.toAsync().subscribeWith().topicFilter("conduit/pk/" + deviceKey + "/up/property")
                .qos(MqttQos.AT_LEAST_ONCE).callback(p -> reports.incrementAndGet()).send().join();
        return client;
    }

    private static void publishRotation(Mqtt5BlockingClient client, String deviceKey, String id, String oldSecret,
                                        String newSecret) throws Exception {
        byte[] message = CredentialDecryptorTest.encrypt(oldSecret, SALT, deviceKey, id, newSecret,
                System.currentTimeMillis() + 600_000).toString().getBytes(StandardCharsets.UTF_8);
        client.publishWith().topic("conduit/pk/" + deviceKey + "/down/credential").qos(MqttQos.AT_LEAST_ONCE)
                .payload(message).send();
    }

    private static Thread start(DeviceSimulator simulator, String deviceKey, String secret) {
        DeviceOverrides overrides = new DeviceOverrides(100.0);
        SimulatedDevice device = new SimulatedDevice(new DeviceCredentials("pk", deviceKey, secret),
                PayloadFormat.STANDARD, (ts, s) -> new java.util.LinkedHashMap<>(Map.of("flow", 1.0)), "光伏逆变器",
                overrides, false);
        Thread t = new Thread(() -> {
            try {
                simulator.runDevices(List.of(device));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "credential-it-simulator");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static boolean hasAck(List<JsonNode> acks, String id, int code) {
        return acks.stream().anyMatch(n -> id.equals(n.path("id").asText()) && n.path("code").asInt(-1) == code);
    }

    private static void awaitReportsAfter(AtomicInteger reports) {
        int before = reports.get();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(reports.get()).isGreaterThan(before + 1));
    }

    @Test
    void rotationRoundTripReconnectsWithTheNewSecretAndKeepsReporting() throws Exception {
        List<JsonNode> acks = new CopyOnWriteArrayList<>();
        AtomicInteger reports = new AtomicInteger();
        setBrokerPassword("cr-1", "old-secret-1", true);
        Mqtt5BlockingClient observer = observer("1", "cr-1", acks, reports);
        Thread sim = start(new DeviceSimulator(EMQX.getHost(), EMQX.getMappedPort(1883), Duration.ofSeconds(1), 0),
                "cr-1", "old-secret-1");
        try {
            await().atMost(Duration.ofSeconds(20)).until(() -> connectedAt("cr-1").isPresent() && reports.get() > 0);
            String before = connectedAt("cr-1").orElseThrow();
            // 平台把新口令登记到 broker，再下发（口令是旧密钥加密的）：只有用新口令才能重连成功
            setBrokerPassword("cr-1", "new-secret-1", false);

            publishRotation(observer, "cr-1", "r-it-1", "old-secret-1", "new-secret-1");

            await().atMost(Duration.ofSeconds(20)).until(() -> hasAck(acks, "r-it-1", 0));
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    connectedAt("cr-1").map(at -> !at.equals(before)).orElse(false));
            awaitReportsAfter(reports);
        } finally {
            sim.interrupt();
            observer.disconnect();
        }
    }

    @Test
    void refusedNewSecretFallsBackToTheOldOneAndRetriesLater() throws Exception {
        List<JsonNode> acks = new CopyOnWriteArrayList<>();
        AtomicInteger reports = new AtomicInteger();
        setBrokerPassword("cr-2", "old-secret-2", true);
        Mqtt5BlockingClient observer = observer("2", "cr-2", acks, reports);
        // 新口令被拒后每 2 秒最多再试一次（协议是 60 秒），每秒检查一次
        Thread sim = start(new DeviceSimulator(EMQX.getHost(), EMQX.getMappedPort(1883), Duration.ofSeconds(1), 0)
                .withCredentialRetry(2_000, 500), "cr-2", "old-secret-2");
        try {
            await().atMost(Duration.ofSeconds(20)).until(() -> connectedAt("cr-2").isPresent() && reports.get() > 0);
            String first = connectedAt("cr-2").orElseThrow();

            // broker 还不认新口令：设备确认后用新口令重连被拒，回退旧口令，上报不中断
            publishRotation(observer, "cr-2", "r-it-2", "old-secret-2", "new-secret-2");

            await().atMost(Duration.ofSeconds(20)).until(() -> hasAck(acks, "r-it-2", 0));
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    connectedAt("cr-2").map(at -> !at.equals(first)).orElse(false));
            String fallback = connectedAt("cr-2").orElseThrow();
            awaitReportsAfter(reports);

            // broker 之后认了新口令（旧口令作废）：设备按重试间隔再试新口令并连上
            setBrokerPassword("cr-2", "new-secret-2", false);
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    connectedAt("cr-2").map(at -> !at.equals(fallback)).orElse(false));
            awaitReportsAfter(reports);
        } finally {
            sim.interrupt();
            observer.disconnect();
        }
    }
}
