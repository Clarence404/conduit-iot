package dev.conduit.e2e;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5ConnAckException;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult;
import dev.conduit.simulator.ApplicationAck;
import dev.conduit.simulator.CredentialResponder;
import dev.conduit.simulator.DeviceCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * 场景 12 使用的、会处理在线轮换密钥的可靠上报设备：带 id 的上报在收到平台业务回执前一直重发（同 {@link ReliableE2eDevice}），
 * 同时订阅 {@code down/credential}，用模拟器的 {@link CredentialResponder}（设备侧协议实现）解密、回确认，
 * 确认发出后断开，下次连接按 responder 选择口令（先新密钥、被拒回退旧密钥）；用新密钥连上后才丢弃旧密钥。
 * 不记录任何密钥。
 */
final class CredentialE2eDevice implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CredentialE2eDevice.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration ACK_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration RETRY_DELAY = Duration.ofMillis(200);
    private static final Duration GIVE_UP_AFTER = Duration.ofMinutes(5);

    private final String host;
    private final int port;
    private final DeviceCredentials credentials;
    private final CredentialResponder responder;
    private final ConcurrentHashMap<String, CompletableFuture<Void>> waiting = new ConcurrentHashMap<>();
    private volatile Mqtt5AsyncClient client;
    /** 最近一次连接尝试使用的口令。 */
    private volatile String lastUsed;
    /** 最近一次成功连接使用的口令。 */
    private volatile String connectedSecret;
    /** 已发出确认的不同轮换 id（transport 重投时同一 id 会被重复确认，只算一次）。 */
    private final java.util.Set<String> ackedRotationIds = ConcurrentHashMap.newKeySet();

    CredentialE2eDevice(String host, int port, DeviceCredentials credentials) {
        this.host = host;
        this.port = port;
        this.credentials = credentials;
        // 新密钥被拒后每 5 秒再试一次（协议规定 60 秒，e2e 缩短以免拖长场景）
        this.responder = new CredentialResponder(credentials.deviceKey(), credentials.secret(), false, new Random(),
                5_000);
        this.connectedSecret = credentials.secret();
    }

    String deviceKey() {
        return credentials.deviceKey();
    }

    String productKey() {
        return credentials.productKey();
    }

    /** 最近一次成功连接使用的口令（轮换完成后即新密钥）。 */
    String connectedSecret() {
        return connectedSecret;
    }

    /** 已发出确认的不同轮换 id（重发同一 id 的确认不重复计）。 */
    java.util.Set<String> ackedRotationIds() {
        return java.util.Set.copyOf(ackedRotationIds);
    }

    /** 当前是否连着。 */
    boolean isConnected() {
        Mqtt5AsyncClient c = client;
        return c != null && c.getState().isConnected();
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
                    ensureConnected();
                    Mqtt5PublishResult result = client.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE)
                            .payload(payload).send().get(PUBLISH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                    if (result.getError().isPresent()) {
                        throw new IllegalStateException(result.getError().get());
                    }
                    acknowledged.get(ACK_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    if (client == null || !client.getState().isConnected()) {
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
     * 未连接时重建客户端：口令由 responder 选择；连接被拒时记下（新密钥被拒则下次回退旧密钥）并抛出由调用方重试；
     * 连上后通知 responder（用新密钥连上才删旧密钥），再订阅业务回执与轮换下行。
     */
    private void ensureConnected() throws InterruptedException, ExecutionException, TimeoutException {
        Mqtt5AsyncClient existing = client;
        if (existing != null && existing.getState().isConnected()) {
            return;
        }
        dropConnection();
        String password = responder.nextPassword(System.currentTimeMillis());
        lastUsed = password;
        Mqtt5AsyncClient created = MqttClient.builder().useMqttVersion5().identifier(deviceKey())
                .serverHost(host).serverPort(port)
                .simpleAuth().username(deviceKey()).password(password.getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth().buildAsync();
        try {
            created.connect().get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Mqtt5ConnAckException) {
                log.info("Device {} was refused with {} secret", deviceKey(),
                        password.equals(connectedSecret) ? "the current" : "a new");
                responder.rejected(password, System.currentTimeMillis());
            }
            throw e;
        }
        client = created;
        responder.connected(password);
        connectedSecret = password;
        created.subscribeWith().topicFilter("conduit/%s/%s/down/ack".formatted(productKey(), deviceKey()))
                .qos(MqttQos.AT_MOST_ONCE)
                .callback(p -> ApplicationAck.id(p.getPayloadAsBytes()).ifPresent(id -> {
                    CompletableFuture<Void> future = waiting.get(id);
                    if (future != null) {
                        future.complete(null);
                    }
                })).send().get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        created.subscribeWith().topicFilter("conduit/%s/%s/down/credential".formatted(productKey(), deviceKey()))
                .qos(MqttQos.AT_LEAST_ONCE)
                .callback(p -> onCredential(created, p.getPayloadAsBytes()))
                .send().get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 收到轮换报文：解密保存、回确认；确认发出后断开，由上报循环按新口令重连。 */
    private void onCredential(Mqtt5AsyncClient connection, byte[] payload) {
        String rotationId = rotationIdOf(payload);
        responder.handle(payload, System.currentTimeMillis()).ifPresent(ack -> {
            log.info("Device {} answers a credential rotation", deviceKey());
            connection.publishWith()
                    .topic("conduit/%s/%s/up/credential".formatted(productKey(), deviceKey()))
                    .qos(MqttQos.AT_LEAST_ONCE).payload(ack).send().whenComplete((result, error) -> {
                        if (error != null) {
                            log.warn("Device {} credential ack failed: {}", deviceKey(), error.toString());
                            return;
                        }
                        if (rotationId != null) {
                            ackedRotationIds.add(rotationId);
                        }
                        if (responder.shouldSwitch(lastUsed, System.currentTimeMillis())) {
                            connection.disconnect();
                        }
                    });
        });
    }

    /** 报文里的轮换 id；解析不了为 null。 */
    private static String rotationIdOf(byte[] payload) {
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
        dropConnection();
    }
}
