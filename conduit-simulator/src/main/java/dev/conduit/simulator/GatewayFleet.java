package dev.conduit.simulator;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAck;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.suback.Mqtt5SubAckReasonCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;

/**
 * 模拟网关的 MQTT 驱动（V0.4-D spec 10）：每台网关一个用自己凭据的 MQTT 5 连接（内存持久会话、自动重连），
 * 每次连上先订阅 {@code down/#}、订阅生效后交给 {@link GatewaySimulator#onConnected()} 发 login；之后每 60 秒一批属性
 * （各网关的首批在一个周期内错开），按回执超时扫描重发；「间歇在线」网关按 {@link IntermittentSchedule} 离线再上线，
 * 离线期间平台据网关断开级联子设备离线，重连后重新 login。与直连设备的 {@link DeviceSimulator} 并行运行、互不阻塞。
 */
public final class GatewayFleet implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(GatewayFleet.class);
    private static final long CONNECT_TIMEOUT_MS = 5_000;
    private static final long SESSION_EXPIRY_SECONDS = 86_400;
    /** 批次周期（spec 10：每 60 秒把名下电表合成一批）。 */
    static final Duration BATCH_INTERVAL = Duration.ofSeconds(60);

    private final String host;
    private final int port;
    private final Duration ackTimeout;
    private final int maxPending;
    private final List<Mqtt5AsyncClient> connected = new ArrayList<>();
    private final ConnectRetry connectRetry;
    /** 按重试策略仍连不上、已跳过的网关 Key（只在 start 的线程里写）。 */
    private final List<String> skipped = new ArrayList<>();
    private final BiPredicate<String, Long> onlinePolicy = IntermittentSchedule::online;
    /** 间歇在线的对账间隔（与直连设备相同）。 */
    private static final long INTERMITTENT_CHECK_MILLIS = 5_000;
    private ScheduledExecutorService scheduler;

    /**
     * @param ackTimeout 等待 down/sub/ack 的超时（与直连设备的业务回执超时相同）
     * @param maxPending 每台网关最多保留的待确认批次数
     */
    public GatewayFleet(String host, int port, Duration ackTimeout, int maxPending) {
        this(host, port, ackTimeout, maxPending, new ConnectRetry());
    }

    /** 可注入重试策略的构造器（测试用）。 */
    GatewayFleet(String host, int port, Duration ackTimeout, int maxPending, ConnectRetry connectRetry) {
        this.connectRetry = connectRetry;
        this.host = host;
        this.port = port;
        this.ackTimeout = ackTimeout;
        this.maxPending = maxPending;
    }

    /**
     * 连接全部网关并开始周期上报，立即返回（调度在守护线程上）。没有网关时什么也不做。
     * 某台网关按重试策略仍连不上时记一条 WARN 并跳过它（不抛出），其余网关与直连设备照常模拟。
     *
     * @throws InterruptedException 连接或重试等待中被中断
     */
    public void start(List<SimulatedGateway> gateways) throws InterruptedException {
        if (gateways.isEmpty()) {
            return;
        }
        AtomicInteger threadCounter = new AtomicInteger();
        scheduler = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "simulator-gateway-" + threadCounter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        long intervalMs = BATCH_INTERVAL.toMillis();
        for (int i = 0; i < gateways.size(); i++) {
            SimulatedGateway gateway = gateways.get(i);
            AtomicReference<Mqtt5AsyncClient> clientRef = new AtomicReference<>();
            GatewaySimulator sim = new GatewaySimulator(gateway,
                    (topic, payload) -> publish(clientRef.get(), gateway.credentials().deviceKey(), topic, payload),
                    this::schedule, ackTimeout, maxPending);
            Mqtt5AsyncClient client;
            try {
                client = connect(gateway, sim, clientRef);
            } catch (IllegalStateException e) {
                skipped.add(gateway.credentials().deviceKey());
                log.warn("Skipping gateway {}: {}", gateway.credentials().deviceKey(), e.getMessage());
                continue;
            }
            log.info("Simulating gateway {} with {} sub-devices, a batch every {} s{}",
                    gateway.credentials().deviceKey(), gateway.children().size(), BATCH_INTERVAL.toSeconds(),
                    gateway.intermittent() ? " (intermittent: 8 min online / 2 min offline)" : "");

            long initialDelay = intervalMs * i / gateways.size();
            scheduler.scheduleAtFixedRate(() -> {
                try {
                    sim.publishBatch(System.currentTimeMillis());
                } catch (RuntimeException e) {
                    log.error("Batch task failed for gateway {}", sim.deviceKey(), e);
                }
            }, initialDelay, intervalMs, TimeUnit.MILLISECONDS);
            long retryScanMs = Math.max(10, Math.min(1000, ackTimeout.toMillis() / 2));
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    sim.resendExpired(System.currentTimeMillis());
                } catch (RuntimeException e) {
                    log.warn("Resend task failed for gateway {}", sim.deviceKey(), e);
                }
            }, retryScanMs, retryScanMs, TimeUnit.MILLISECONDS);
            if (gateway.intermittent()) {
                scheduleIntermittent(client, gateway, sim);
            }
        }
    }

    /** 已连上并开始模拟的网关数。 */
    int startedCount() {
        return connected.size();
    }

    /** 连不上而被跳过的网关 Key（按 start 时的顺序）。 */
    List<String> skippedKeys() {
        return List.copyOf(skipped);
    }

    /** 停止调度并断开全部网关连接。 */
    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        for (Mqtt5AsyncClient client : connected) {
            try {
                client.disconnect().join();
            } catch (RuntimeException e) {
                log.debug("Gateway disconnect failed: {}", e.getMessage());
            }
        }
    }

    /** 延迟执行回执；调度器已关闭（模拟结束）时丢弃。 */
    private void schedule(Runnable task, long delayMillis) {
        try {
            scheduler.schedule(task, delayMillis, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            log.debug("Scheduler closed, dropping a gateway reply");
        }
    }

    /**
     * 连接一台网关，失败时按 connectRetry 重试；每次尝试新建客户端，失败的立即断开（停止其自动重连）。
     * 成功的加入 connected，由 close 统一断开。
     */
    private Mqtt5AsyncClient connect(SimulatedGateway gateway, GatewaySimulator sim,
                                     AtomicReference<Mqtt5AsyncClient> clientRef) throws InterruptedException {
        DeviceCredentials d = gateway.credentials();
        return connectRetry.call("gateway " + d.deviceKey() + " to " + host + ":" + port, () -> {
            CompletableFuture<Void> firstSubscription = new CompletableFuture<>();
            Mqtt5AsyncClient client = buildClient(d, sim, clientRef, firstSubscription);
            clientRef.set(client);
            try {
                connect(client, d).get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                firstSubscription.get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                try {
                    client.disconnect().join();
                } catch (RuntimeException ignored) {
                    // 从未连上的客户端断开失败无妨，只为停止自动重连
                }
                throw e;
            }
            connected.add(client);
            return client;
        });
    }

    /** 以网关自己的凭据发起连接（保留持久会话）。 */
    private static CompletableFuture<Mqtt5ConnAck> connect(Mqtt5AsyncClient client, DeviceCredentials d) {
        return client.connectWith().cleanStart(false).sessionExpiryInterval(SESSION_EXPIRY_SECONDS)
                .simpleAuth().username(d.deviceKey()).password(d.secret().getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth().send();
    }

    /** 构造网关的 MQTT 5 客户端：每次连接（含自动重连）都重新订阅 down/#，订阅生效后发 login。 */
    private Mqtt5AsyncClient buildClient(DeviceCredentials d, GatewaySimulator sim,
                                         AtomicReference<Mqtt5AsyncClient> clientRef,
                                         CompletableFuture<Void> firstSubscription) {
        return MqttClient.builder().useMqttVersion5()
                .identifier(d.deviceKey())
                .serverHost(host).serverPort(port)
                .automaticReconnectWithDefaultConfig()
                .addConnectedListener(context -> {
                    Mqtt5AsyncClient client = clientRef.get();
                    if (client == null) {
                        firstSubscription.completeExceptionally(
                                new IllegalStateException("MQTT client unavailable while subscribing"));
                        return;
                    }
                    client.subscribeWith().topicFilter(sim.downlinkFilter()).qos(MqttQos.AT_LEAST_ONCE)
                            .callback(publish -> sim.onMessage(publish.getTopic().toString(),
                                    publish.getPayloadAsBytes()))
                            .send().whenComplete((ack, error) -> {
                                if (error == null && ack.getReasonCodes().stream()
                                        .noneMatch(Mqtt5SubAckReasonCode::isError)) {
                                    firstSubscription.complete(null);
                                    sim.onConnected();
                                } else {
                                    String problem = error != null ? error.getMessage()
                                            : String.valueOf(ack.getReasonCodes());
                                    firstSubscription.completeExceptionally(
                                            new IllegalStateException("downlink subscription failed: " + problem));
                                    log.warn("Gateway {} could not subscribe to its downlink: {}", d.deviceKey(),
                                            problem);
                                }
                            });
                })
                .simpleAuth().username(d.deviceKey()).password(d.secret().getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth()
                .buildAsync();
    }

    /**
     * 「间歇在线」网关的上下线：每 5 秒按作息对账一次，应离线而在线则干净断开（停止批次与重发），
     * 应在线而离线则重新连接（连接监听器会重订阅并重新 login）。
     */
    private void scheduleIntermittent(Mqtt5AsyncClient client, SimulatedGateway gateway, GatewaySimulator sim) {
        DeviceCredentials d = gateway.credentials();
        AtomicBoolean offline = new AtomicBoolean();
        AtomicBoolean busy = new AtomicBoolean();
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                boolean wantOnline = onlinePolicy.test(d.deviceKey(), System.currentTimeMillis());
                if (wantOnline != offline.get() || !busy.compareAndSet(false, true)) {
                    return;
                }
                if (wantOnline) {
                    log.info("Intermittent gateway {} going online", d.deviceKey());
                    connect(client, d).whenComplete((ack, error) -> {
                        if (error == null) {
                            offline.set(false);
                            sim.setOffline(false);
                        } else {
                            log.warn("Intermittent gateway {} cannot reconnect, will retry: {}", d.deviceKey(),
                                    error.getMessage());
                        }
                        busy.set(false);
                    });
                } else {
                    log.info("Intermittent gateway {} going offline", d.deviceKey());
                    offline.set(true);
                    sim.setOffline(true);
                    try {
                        client.disconnect().join();
                    } catch (RuntimeException e) {
                        log.debug("Gateway {} disconnect failed: {}", d.deviceKey(), e.getMessage());
                    }
                    busy.set(false);
                }
            } catch (RuntimeException e) {
                busy.set(false);
                log.warn("Intermittent schedule failed for gateway {}", d.deviceKey(), e);
            }
        }, INTERMITTENT_CHECK_MILLIS, INTERMITTENT_CHECK_MILLIS, TimeUnit.MILLISECONDS);
    }

    /** 以 QoS 1 发布；失败只记 WARN，属性批次留在待确认队列由超时重发。 */
    private static void publish(Mqtt5AsyncClient client, String gatewayKey, String topic, byte[] payload) {
        if (client == null) {
            return;
        }
        client.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE).payload(payload).send()
                .whenComplete((result, error) -> {
                    String problem = error != null ? String.valueOf(error.getMessage())
                            : DeviceSimulator.problemOf(result);
                    if (problem != null) {
                        log.warn("Gateway {} publish failed: {}", gatewayKey, problem);
                    }
                });
    }
}
