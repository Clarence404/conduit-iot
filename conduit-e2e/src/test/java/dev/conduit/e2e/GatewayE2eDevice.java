package dev.conduit.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult;
import dev.conduit.simulator.ApplicationAck;
import dev.conduit.simulator.DeviceCredentials;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * 网关场景（V0.4-D）使用的网关：用网关自己的凭据连设备监听器，订阅 {@code down/#}；每次（重）连接后对全部子设备发
 * {@code up/sub/login}（平台不记忆网关重连前的子设备在线状态）。批量属性带批次 id，收到对应的 {@code down/sub/ack}
 * 之前一直保留并原样重发（同一 id、同一 ts），与 {@link ReliableE2eDevice} 的可靠上报同一语义。
 */
final class GatewayE2eDevice implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration PUBLISH_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration ACK_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration RETRY_DELAY = Duration.ofMillis(200);
    private static final Duration GIVE_UP_AFTER = Duration.ofMinutes(3);

    private final String host;
    private final int port;
    private final DeviceCredentials credentials;
    private final List<String> children;
    private final AtomicInteger retransmissions = new AtomicInteger();
    private final AtomicInteger logins = new AtomicInteger();
    private final ConcurrentHashMap<String, CompletableFuture<Void>> waiting = new ConcurrentHashMap<>();
    private volatile Mqtt5AsyncClient client;

    /**
     * @param children 绑定给本网关的子设备 Key，每次连接后整体 login
     */
    GatewayE2eDevice(String host, int port, DeviceCredentials credentials, List<String> children) {
        this.host = host;
        this.port = port;
        this.credentials = credentials;
        this.children = List.copyOf(children);
    }

    String deviceKey() {
        return credentials.deviceKey();
    }

    /** 累计重发次数（每批第一次之外的发送），仅观测。 */
    int retransmissions() {
        return retransmissions.get();
    }

    /** 累计 login 次数（每次建立连接一次），仅观测。 */
    int logins() {
        return logins.get();
    }

    /** 建立连接、订阅并 login 全部子设备（已连接时不做任何事）。 */
    synchronized void connect() throws InterruptedException, ExecutionException, TimeoutException {
        ensureConnected();
    }

    /**
     * 发一批属性并等到平台回执：每台子设备一个条目，条目的 ts 由调用方给出（同一批内与跨批都严格递增）。
     * 没等到 {@code down/sub/ack} 就原样重发；PUBACK 只表示本次发送完成。
     *
     * @param batchId 批次 id
     * @param entries 条目（每个含 deviceKey / ts / params，standard-json 形式）
     * @param stopped 返回 true 时放弃
     * @throws IllegalStateException 超过 {@link #GIVE_UP_AFTER} 仍未收到回执
     */
    void publishBatchUntilAcked(String batchId, List<Map<String, Object>> entries, BooleanSupplier stopped)
            throws InterruptedException {
        byte[] payload = json(Map.of("id", batchId, "devices", entries));
        String topic = topic("up/sub/property");
        CompletableFuture<Void> acknowledged = new CompletableFuture<>();
        waiting.put(batchId, acknowledged);
        long deadline = System.nanoTime() + GIVE_UP_AFTER.toNanos();
        int attempts = 0;
        try {
            while (!stopped.getAsBoolean() && !acknowledged.isDone()) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("Gateway " + deviceKey() + " got no down/sub/ack for batch "
                            + batchId + " within " + GIVE_UP_AFTER);
                }
                try {
                    synchronized (this) {
                        ensureConnected();
                    }
                    attempts++;
                    Mqtt5PublishResult result = client.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE)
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
            if (attempts > 1) {
                retransmissions.addAndGet(attempts - 1);
            }
            waiting.remove(batchId, acknowledged);
        }
    }

    /** 未连接时重建客户端：连接、订阅 down/#、对全部子设备 login（QoS 1，等 PUBACK）。调用方持有本对象锁。 */
    private void ensureConnected() throws InterruptedException, ExecutionException, TimeoutException {
        Mqtt5AsyncClient current = client;
        if (current != null && current.getState().isConnected()) {
            return;
        }
        dropConnection();
        Mqtt5AsyncClient c = MqttClient.builder().useMqttVersion5().identifier(deviceKey())
                .serverHost(host).serverPort(port)
                .simpleAuth().username(deviceKey()).password(credentials.secret().getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth().buildAsync();
        try {
            c.connect().get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            c.subscribeWith().topicFilter(topic("down/#")).qos(MqttQos.AT_LEAST_ONCE)
                    .callback(p -> {
                        if (p.getTopic().toString().endsWith("/down/sub/ack")) {
                            ApplicationAck.id(p.getPayloadAsBytes()).ifPresent(id -> {
                                CompletableFuture<Void> future = waiting.get(id);
                                if (future != null) {
                                    future.complete(null);
                                }
                            });
                        }
                    }).send().get(CONNECT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            Mqtt5PublishResult login = c.publishWith().topic(topic("up/sub/login")).qos(MqttQos.AT_LEAST_ONCE)
                    .payload(json(Map.of("devices", children))).send()
                    .get(PUBLISH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            if (login.getError().isPresent()) {
                throw new IllegalStateException(login.getError().get());
            }
        } catch (ExecutionException | TimeoutException | RuntimeException | InterruptedException e) {
            c.disconnect();
            throw e;
        }
        logins.incrementAndGet();
        client = c;
    }

    private String topic(String suffix) {
        return "conduit/%s/%s/%s".formatted(credentials.productKey(), deviceKey(), suffix);
    }

    private static byte[] json(Object value) {
        try {
            return JSON.writeValueAsBytes(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void dropConnection() {
        Mqtt5AsyncClient c = client;
        client = null;
        if (c != null) {
            try {
                c.disconnect().get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 连接本就不可用时断开会失败。
            }
        }
    }

    /** 正常断开（发 DISCONNECT），平台据此级联子设备离线。 */
    @Override
    public synchronized void close() {
        dropConnection();
    }
}
