package dev.conduit.e2e;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult;
import dev.conduit.simulator.ApplicationAck;
import dev.conduit.simulator.DeviceCredentials;
import dev.conduit.simulator.FirmwareDownloader;
import dev.conduit.simulator.OtaResponder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * 场景 13 使用的、会处理 OTA 固件升级的可靠上报设备：带 id 的上报在收到平台业务回执前一直重发（同 {@link ReliableE2eDevice}），
 * 同时订阅 {@code down/ota}，用模拟器的 {@link OtaResponder}（设备侧协议实现）经 HTTP 下载、校验并依序回进度；
 * 安装成功后断开（模拟重启），立即以新版本重连，每次连上都先 {@code inform} 当前版本。
 * 通知含下载令牌，不记录载荷。
 */
final class OtaE2eDevice implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(OtaE2eDevice.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration ACK_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration RETRY_DELAY = Duration.ofMillis(200);
    private static final Duration GIVE_UP_AFTER = Duration.ofMinutes(5);

    private final String host;
    private final int port;
    private final DeviceCredentials credentials;
    private final OtaResponder responder;
    private final ConcurrentHashMap<String, CompletableFuture<Void>> waiting = new ConcurrentHashMap<>();
    /** 下载与安装会阻塞，不放在 MQTT 回调线程上。 */
    private final ExecutorService otaThread = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "e2e-ota-device");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger notificationsReceived = new AtomicInteger();
    private final java.util.Set<String> upgradeIds = ConcurrentHashMap.newKeySet();
    private volatile Mqtt5AsyncClient client;
    private volatile boolean closed;

    OtaE2eDevice(String host, int port, DeviceCredentials credentials, String initialVersion) {
        this.host = host;
        this.port = port;
        this.credentials = credentials;
        this.responder = new OtaResponder(initialVersion, false, "", new FirmwareDownloader());
    }

    String deviceKey() {
        return credentials.deviceKey();
    }

    String productKey() {
        return credentials.productKey();
    }

    /** 收到的升级通知条数（含 transport 重投的重复通知）。 */
    int notificationsReceived() {
        return notificationsReceived.get();
    }

    /** 收到过的不同升级 id。 */
    java.util.Set<String> upgradeIds() {
        return java.util.Set.copyOf(upgradeIds);
    }

    /** 当前固件版本。 */
    String currentVersion() {
        return responder.currentVersion();
    }

    /** 设备最近一次下载内容的 SHA-256（没下载过为 null）。 */
    String downloadedSha256() {
        return responder.lastDownloadSha256();
    }

    /** 重发同一载荷直到收到匹配业务回执（逻辑同 {@link ReliableE2eDevice}）；stopped 为 true 时放弃。 */
    void publishUntilPlatformAcked(String topic, String id, byte[] payload, BooleanSupplier stopped)
            throws InterruptedException {
        CompletableFuture<Void> acknowledged = new CompletableFuture<>();
        waiting.put(id, acknowledged);
        long deadline = System.nanoTime() + GIVE_UP_AFTER.toNanos();
        try {
            while (!stopped.getAsBoolean() && !acknowledged.isDone()) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("Device " + deviceKey()
                            + " did not receive platform ack within " + GIVE_UP_AFTER);
                }
                try {
                    Mqtt5AsyncClient c = ensureConnected();
                    Mqtt5PublishResult result = c.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE)
                            .payload(payload).send().get(PUBLISH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    if (result.getError().isPresent()) {
                        throw new IllegalStateException(result.getError().get());
                    }
                    acknowledged.get(ACK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    Mqtt5AsyncClient c = client;
                    if (c == null || !c.getState().isConnected()) {
                        dropConnection();
                    }
                } catch (ExecutionException | RuntimeException e) {
                    dropConnection();
                    Thread.sleep(RETRY_DELAY.toMillis());
                }
            }
        } finally {
            waiting.remove(id, acknowledged);
        }
    }

    /**
     * 未连接时重建客户端，连上后订阅业务回执与 {@code down/ota}，再 {@code inform} 当前版本（每次连上都发）。
     * 上报线程与升级线程都会调用，串行执行，避免同时建两个同 clientId 的连接。
     */
    synchronized Mqtt5AsyncClient ensureConnected() throws InterruptedException, ExecutionException,
            TimeoutException {
        Mqtt5AsyncClient existing = client;
        if (existing != null && existing.getState().isConnected()) {
            return existing;
        }
        dropConnection();
        Mqtt5AsyncClient created = MqttClient.builder().useMqttVersion5().identifier(deviceKey())
                .serverHost(host).serverPort(port)
                .simpleAuth().username(deviceKey()).password(credentials.secret().getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth().buildAsync();
        created.connect().get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        created.subscribeWith().topicFilter("conduit/%s/%s/down/ack".formatted(productKey(), deviceKey()))
                .qos(MqttQos.AT_MOST_ONCE)
                .callback(p -> ApplicationAck.id(p.getPayloadAsBytes()).ifPresent(id -> {
                    CompletableFuture<Void> future = waiting.get(id);
                    if (future != null) {
                        future.complete(null);
                    }
                })).send().get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        created.subscribeWith().topicFilter("conduit/%s/%s/down/ota".formatted(productKey(), deviceKey()))
                .qos(MqttQos.AT_LEAST_ONCE)
                .callback(p -> onOta(p.getPayloadAsBytes()))
                .send().get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        client = created;
        publishOta(created, responder.inform());
        log.info("Device {} connected, informed firmware {}", deviceKey(), responder.currentVersion());
        return created;
    }

    /** 收到升级通知：在升级线程上处理。 */
    private void onOta(byte[] payload) {
        notificationsReceived.incrementAndGet();
        String id = idOf(payload);
        if (id != null) {
            upgradeIds.add(id);
        }
        otaThread.execute(() -> upgrade(payload));
    }

    /** 下载、校验、依序回进度；安装成功后断开并以新版本重连（重连时 inform）。失败只记日志，由场景断言兜底。 */
    private void upgrade(byte[] payload) {
        try {
            List<byte[]> messages = responder.handle(payload, System.currentTimeMillis());
            for (byte[] message : messages) {
                publishOta(ensureConnected(), message);
            }
            String version = responder.pendingVersion();
            if (version == null) {
                return;
            }
            log.info("Device {} installed firmware {}, restarting", deviceKey(), version);
            synchronized (this) {
                responder.installed(version);
                dropConnection();
            }
            for (int attempt = 1; !closed; attempt++) {
                try {
                    ensureConnected();
                    return;
                } catch (ExecutionException | TimeoutException | RuntimeException e) {
                    log.info("Device {} reconnect after restart failed (attempt {}): {}", deviceKey(), attempt,
                            e.toString());
                    Thread.sleep(500);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Device {} OTA handling failed: {}", deviceKey(), e.toString());
        }
    }

    /** QoS 1 发到 up/ota 并等 PUBACK。 */
    private void publishOta(Mqtt5AsyncClient c, byte[] message) throws InterruptedException, ExecutionException,
            TimeoutException {
        Mqtt5PublishResult result = c.publishWith().topic("conduit/%s/%s/up/ota".formatted(productKey(), deviceKey()))
                .qos(MqttQos.AT_LEAST_ONCE).payload(message).send()
                .get(PUBLISH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        if (result.getError().isPresent()) {
            throw new IllegalStateException(result.getError().get());
        }
    }

    /** 报文里的升级 id；解析不了为 null。 */
    private static String idOf(byte[] payload) {
        try {
            String id = new com.fasterxml.jackson.databind.ObjectMapper().readTree(payload).path("id").asText("");
            return id.isEmpty() ? null : id;
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    private void dropConnection() {
        Mqtt5AsyncClient c = client;
        client = null;
        if (c != null) {
            try {
                c.disconnect().get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 连接可能已经断开
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        otaThread.shutdownNow();
        dropConnection();
    }
}
