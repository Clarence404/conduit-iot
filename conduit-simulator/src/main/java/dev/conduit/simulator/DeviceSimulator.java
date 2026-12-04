package dev.conduit.simulator;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.lifecycle.MqttDisconnectSource;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5ConnAckException;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientDisconnectedContext;
import com.hivemq.client.mqtt.mqtt5.lifecycle.Mqtt5ClientReconnector;
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAck;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult;
import com.hivemq.client.mqtt.mqtt5.message.publish.puback.Mqtt5PubAck;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.suback.Mqtt5SubAck;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.suback.Mqtt5SubAckReasonCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 每台设备一个 MQTT 连接，按固定周期以 QoS1 上报；消息收到平台业务回执后才从内存队列删除，超时原样重发。
 * 各设备的首次上报在一个周期内均匀错开，并有自己的上报格式与读数来源（{@link SimulatedDevice}）。
 */
public class DeviceSimulator {

    private static final Logger log = LoggerFactory.getLogger(DeviceSimulator.class);
    private static final long CONNECT_TIMEOUT_MS = 5_000;
    private static final long SESSION_EXPIRY_SECONDS = 86_400;
    static final Duration DEFAULT_COMPLETION_TIMEOUT = Duration.ofMinutes(10);
    static final Duration DEFAULT_ACK_TIMEOUT = Duration.ofSeconds(30);
    static final int DEFAULT_MAX_PENDING = 1000;

    private final String host;
    private final int port;
    private final Duration interval;
    private final int messagesPerDevice;
    private final Duration completionTimeout;
    private final PayloadFormat format;
    private final boolean operatingState;
    private final Duration ackTimeout;
    private final int maxPending;
    private ConnectRetry connectRetry = new ConnectRetry();
    /** 间歇在线设备此刻是否应在线；测试可替换为更短的作息。 */
    private java.util.function.BiPredicate<String, Long> onlinePolicy = IntermittentSchedule::online;
    private long intermittentCheckMillis = 5_000;
    /** 新密钥被拒后再次尝试的间隔（协议规定 60 秒），与对账新旧密钥的检查间隔；测试可缩短。 */
    private long credentialRetryMillis = CredentialResponder.DEFAULT_RETRY_MILLIS;
    private long credentialCheckMillis = 5_000;
    /** 模拟设备启动时的固件版本与下载地址改写（V0.4-C），见 {@link #withOta}。 */
    private String firmwareVersion = "1.0.0";
    private String otaUrlBase = "";
    /** OTA 进度报文之间的间隔、安装后到断开（模拟安装耗时）、断开到重连（模拟重启）的时长。 */
    static final long OTA_STEP_MILLIS = 500;
    static final long OTA_INSTALL_MILLIS = 2_000;
    static final long OTA_RESTART_MILLIS = 3_000;

    public DeviceSimulator(String host, int port, Duration interval, int messagesPerDevice) {
        this(host, port, interval, messagesPerDevice, DEFAULT_COMPLETION_TIMEOUT, PayloadFormat.STANDARD, false);
    }

    public DeviceSimulator(String host, int port, Duration interval, int messagesPerDevice,
                           Duration completionTimeout) {
        this(host, port, interval, messagesPerDevice, completionTimeout, PayloadFormat.STANDARD, false);
    }

    public DeviceSimulator(String host, int port, Duration interval, int messagesPerDevice,
                           Duration completionTimeout, PayloadFormat format) {
        this(host, port, interval, messagesPerDevice, completionTimeout, format, false);
    }

    /**
     * 完整构造器。format 与 operatingState 只用于 {@link #run(List)}（演示电表）；{@link #runDevices(List)} 按每台设备自己的设置。
     *
     * @param messagesPerDevice 每台设备的上报条数，0 表示一直运行
     * @param operatingState    run(List) 时是否附带运行状态 st；只有产品物模型中 st 为 ENUM 时才应开启（列类型全表共享，
     *                          无物模型的产品会把 st 存成浮点列，与演示产品的整数列冲突）
     */
    public DeviceSimulator(String host, int port, Duration interval, int messagesPerDevice,
                           Duration completionTimeout, PayloadFormat format, boolean operatingState) {
        this(host, port, interval, messagesPerDevice, completionTimeout, format, operatingState,
                DEFAULT_ACK_TIMEOUT, DEFAULT_MAX_PENDING);
    }

    /** 完整构造器，可配置业务回执超时和每台设备的待确认上限。 */
    public DeviceSimulator(String host, int port, Duration interval, int messagesPerDevice,
                           Duration completionTimeout, PayloadFormat format, boolean operatingState,
                           Duration ackTimeout, int maxPending) {
        this.host = host;
        this.port = port;
        this.interval = interval;
        this.messagesPerDevice = messagesPerDevice;
        this.completionTimeout = completionTimeout;
        this.format = format;
        this.operatingState = operatingState;
        if (ackTimeout.isZero() || ackTimeout.isNegative()) {
            throw new IllegalArgumentException("ackTimeout must be positive");
        }
        if (maxPending < 1) {
            throw new IllegalArgumentException("maxPending must be at least 1");
        }
        this.ackTimeout = ackTimeout;
        this.maxPending = maxPending;
    }

    /** 替换间歇在线作息与对账间隔（测试用）。 */
    DeviceSimulator withIntermittent(java.util.function.BiPredicate<String, Long> policy, long checkMillis) {
        this.onlinePolicy = policy;
        this.intermittentCheckMillis = checkMillis;
        return this;
    }

    /** 替换新密钥被拒后的重试间隔与检查间隔（测试用）。 */
    DeviceSimulator withCredentialRetry(long retryMillis, long checkMillis) {
        this.credentialRetryMillis = retryMillis;
        this.credentialCheckMillis = checkMillis;
        return this;
    }

    /**
     * 设置模拟设备启动时的固件版本（每台设备各自在内存中升级）与下载地址改写的「协议 + 主机 + 端口」（空串不改写）。
     */
    DeviceSimulator withOta(String initialFirmwareVersion, String urlBase) {
        this.firmwareVersion = initialFirmwareVersion;
        this.otaUrlBase = urlBase == null ? "" : urlBase;
        return this;
    }

    /** 替换连接重试策略（测试用较短的间隔与次数）。 */
    DeviceSimulator withConnectRetry(ConnectRetry retry) {
        this.connectRetry = retry;
        return this;
    }

    /** 以演示电表读数模拟这些设备（构造时的 format 与 operatingState），语义同 {@link #runDevices(List)}。 */
    public void run(List<DeviceCredentials> devices) throws InterruptedException {
        runDevices(devices.stream().map(d -> SimulatedDevice.demo(d, format, operatingState)).toList());
    }

    /**
     * 连接所有设备并按周期上报，阻塞到结束。messagesPerDevice &gt; 0 时为有限模式：每台发完即结束，
     * 超过 completionTimeout 未收到全部平台业务回执或生成任务失败则抛 IllegalStateException；否则无限运行直到被中断。
     * 每台设备的首次连接按 connectRetry 重试（默认间隔 2 秒、最多 15 次），仍连不上则抛异常；
     * 结束时（含异常）关闭线程池并断开所有连接。
     *
     * @throws IllegalStateException 某台设备重试后仍连不上、超时未确认完毕或上报生成任务失败
     */
    public void runDevices(List<SimulatedDevice> devices) throws InterruptedException {
        boolean finite = messagesPerDevice > 0;
        long intervalMs = interval.toMillis();
        AtomicInteger threadCounter = new AtomicInteger();
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4, r -> {
            Thread t = new Thread(r, "simulator-" + threadCounter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        // OTA 下载与升级流程（含等待安装、重启）会阻塞，放在单独的线程池，不占上报调度线程
        java.util.concurrent.ExecutorService otaExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "simulator-ota-" + threadCounter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        FirmwareDownloader downloader = new FirmwareDownloader();
        CountDownLatch finished = new CountDownLatch(finite ? devices.size() : 1);
        AtomicInteger failedDevices = new AtomicInteger();
        AtomicInteger doneMessages = new AtomicInteger();
        List<Mqtt5AsyncClient> connected = new ArrayList<>();

        try {
            List<Mqtt5AsyncClient> clients = new ArrayList<>();
            List<PendingReportQueue> queues = new ArrayList<>();
            List<CredentialHandler> credentialHandlers = new ArrayList<>();
            // 「间歇在线」设备离线期间为 true：不产生新数据、不重发
            List<AtomicBoolean> offline = new ArrayList<>();
            for (SimulatedDevice device : devices) {
                offline.add(new AtomicBoolean());
                PendingReportQueue queue = new PendingReportQueue(maxPending);
                AtomicInteger completed = new AtomicInteger();
                queues.add(queue);
                CommandResponder responder = new CommandResponder(java.time.Clock.systemUTC(), new java.util.Random());
                ShadowResponder shadow = new ShadowResponder(new java.util.Random());
                CredentialHandler credential = new CredentialHandler(scheduler, device,
                        new CredentialResponder(device.credentials().deviceKey(), device.credentials().secret(),
                                device.rejectsRotation(), new java.util.Random(), credentialRetryMillis));
                credentialHandlers.add(credential);
                OtaHandler ota = new OtaHandler(otaExecutor, device, credential,
                        new OtaResponder(firmwareVersion, device.failsInstall(), otaUrlBase, downloader));
                clients.add(connect(device.credentials(), connected, scheduler, device, responder, shadow, credential, ota,
                        id -> {
                    if (queue.acknowledge(id)) {
                        int totalDone = doneMessages.incrementAndGet();
                        log.debug("Platform ack received: deviceKey={} id={} pending={} totalDone={}",
                                device.credentials().deviceKey(), id, queue.size(), totalDone);
                        if (finite && completed.incrementAndGet() == messagesPerDevice) {
                            finished.countDown();
                        }
                    } else {
                        log.debug("Ignoring unknown or duplicate platform ack: deviceKey={} id={}",
                                device.credentials().deviceKey(), id);
                    }
                }));
            }

            for (int i = 0; i < devices.size(); i++) {
                SimulatedDevice device = devices.get(i);
                DeviceCredentials d = device.credentials();
                Mqtt5AsyncClient client = clients.get(i);
                PendingReportQueue queue = queues.get(i);
                String topic = "conduit/%s/%s/up/property".formatted(d.productKey(), d.deviceKey());
                AtomicInteger sent = new AtomicInteger();
                AtomicLong lastTs = new AtomicLong();
                AtomicBoolean deviceFailed = new AtomicBoolean();
                AtomicBoolean deviceOffline = offline.get(i);
                long initialDelay = intervalMs * i / Math.max(1, devices.size());

                scheduler.scheduleAtFixedRate(() -> {
                    try {
                        if (deviceFailed.get() || deviceOffline.get() || (finite && sent.get() >= messagesPerDevice)
                                || !queue.hasCapacity()) {
                            return;
                        }
                        int seq = sent.get() + 1;
                        long ts = Math.max(System.currentTimeMillis(), lastTs.get() + 1);
                        Map<String, Object> reading = device.readings().next(ts, intervalMs / 1000.0);
                        String id = d.deviceKey() + "-" + seq;
                        byte[] payload = device.format().encode(id, ts, reading);
                        long now = System.currentTimeMillis();
                        if (!queue.offer(id, topic, payload, now)) {
                            return;
                        }
                        sent.incrementAndGet();
                        lastTs.set(ts);
                        log.debug("Publishing {} seq={} ts={} bytes={}", d.deviceKey(), seq, ts, payload.length);
                        if (log.isTraceEnabled()) {
                            String body = new String(payload, StandardCharsets.UTF_8);
                            log.trace("Payload of {}: {}", d.deviceKey(),
                                    body.length() <= 256 ? body : body.substring(0, 256) + "...(truncated)");
                        }
                        publish(client, d.deviceKey(), topic, payload);
                    } catch (RuntimeException e) {
                        log.error("Report task failed for {}", d.deviceKey(), e);
                        if (finite && deviceFailed.compareAndSet(false, true)) {
                            failedDevices.incrementAndGet();
                            finished.countDown();
                        }
                    }
                }, initialDelay, intervalMs, TimeUnit.MILLISECONDS);

                long retryScanMs = Math.max(10, Math.min(1000, ackTimeout.toMillis() / 2));
                scheduler.scheduleWithFixedDelay(() -> {
                    if (deviceOffline.get()) {
                        return;
                    }
                    for (PendingReportQueue.PendingReport report
                            : queue.claimExpired(System.currentTimeMillis(), ackTimeout)) {
                        log.debug("Platform ack timed out, resending: deviceKey={} id={}", d.deviceKey(), report.id());
                        publish(client, d.deviceKey(), report.topic(), report.payload());
                    }
                }, retryScanMs, retryScanMs, TimeUnit.MILLISECONDS);

                CredentialHandler credential = credentialHandlers.get(i);
                scheduler.scheduleWithFixedDelay(() -> credential.cycleIfNeeded(client, deviceOffline),
                        credentialCheckMillis, credentialCheckMillis, TimeUnit.MILLISECONDS);

                if (device.intermittent()) {
                    scheduleIntermittent(scheduler, client, d, deviceOffline, credential);
                }
            }

            log.info("Simulating {} devices every {} ms", devices.size(), intervalMs);
            if (finite) {
                boolean completedInTime = finished.await(completionTimeout.toMillis(), TimeUnit.MILLISECONDS);
                if (!completedInTime) {
                    throw new IllegalStateException("Simulator did not finish within " + completionTimeout
                            + ": " + doneMessages.get() + " of " + (long) devices.size() * messagesPerDevice
                            + " messages acknowledged, " + failedDevices.get() + " device tasks failed");
                }
                if (failedDevices.get() > 0) {
                    throw new IllegalStateException(failedDevices.get() + " device report tasks failed");
                }
            } else {
                finished.await();
            }
        } finally {
            scheduler.shutdownNow();
            otaExecutor.shutdownNow();
            for (Mqtt5AsyncClient c : connected) {
                disconnectQuietly(c);
            }
        }
    }

    /**
     * 连接一台设备，失败时按 connectRetry 重试。每次尝试新建客户端；失败的客户端立即断开（停止其自动重连），
     * 成功的加入 connected，由 runDevices 结束时统一断开。
     *
     * @throws IllegalStateException 重试次数用尽
     */
    private Mqtt5AsyncClient connect(DeviceCredentials d, List<Mqtt5AsyncClient> connected,
                                     ScheduledExecutorService scheduler, SimulatedDevice device,
                                     CommandResponder responder, ShadowResponder shadow, CredentialHandler credential,
                                     OtaHandler ota, Consumer<String> onAck)
            throws InterruptedException {
        return connectRetry.call("device " + d.deviceKey() + " to " + host + ":" + port, () -> {
            CompletableFuture<Void> firstSubscription = new CompletableFuture<>();
            AtomicReference<Mqtt5AsyncClient> reference = new AtomicReference<>();
            Mqtt5AsyncClient client = buildClient(d, reference, firstSubscription, onAck,
                    new CommandHandler(scheduler, device, responder), new ShadowHandler(scheduler, device, shadow),
                    credential, ota);
            reference.set(client);
            try {
                credential.connect(client).get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                firstSubscription.get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (Exception e) {
                disconnectQuietly(client);
                throw e;
            }
            connected.add(client);
            log.debug("Device {} connected to {}:{}", d.deviceKey(), host, port);
            return client;
        });
    }

    /** 构造一台设备的 MQTT5 客户端；每次连接都安装回执订阅，避免会话丢失后停止接收回执。 */
    private Mqtt5AsyncClient buildClient(DeviceCredentials d, AtomicReference<Mqtt5AsyncClient> reference,
                                         CompletableFuture<Void> firstSubscription, Consumer<String> onAck,
                                         CommandHandler commands, ShadowHandler shadow,
                                         CredentialHandler credentials, OtaHandler ota) {
        String ackTopic = "conduit/%s/%s/down/ack".formatted(d.productKey(), d.deviceKey());
        return MqttClient.builder().useMqttVersion5()
                .identifier(d.deviceKey())
                .serverHost(host).serverPort(port)
                .automaticReconnectWithDefaultConfig()
                .addConnectedListener(context -> {
                    Mqtt5AsyncClient client = reference.get();
                    if (client == null) {
                        firstSubscription.completeExceptionally(
                                new IllegalStateException("MQTT client unavailable while subscribing"));
                        return;
                    }
                    credentials.onConnected();
                    subscribeForCommands(client, d, commands);
                    subscribeForShadow(client, d, shadow);
                    subscribeForCredentials(client, d, credentials);
                    subscribeForOta(client, d, ota);
                    subscribeForAcks(client, ackTopic, d.deviceKey(), onAck).whenComplete((ignored, error) -> {
                        if (error == null) {
                            firstSubscription.complete(null);
                            log.debug("Device {} subscribed to {}", d.deviceKey(), ackTopic);
                        } else {
                            firstSubscription.completeExceptionally(error);
                            log.warn("Device {} could not subscribe to platform acks: {}", d.deviceKey(),
                                    error.getMessage());
                        }
                    });
                })
                // 非客户端主动的断线（含连接被拒）：记下被拒的口令，并为自动重连选择下一次使用的口令
                .addDisconnectedListener(context -> {
                    if (context.getCause() instanceof Mqtt5ConnAckException) {
                        credentials.onConnectionRefused();
                    }
                    if (context.getSource() != MqttDisconnectSource.CLIENT) {
                        credentials.applyToReconnect(((Mqtt5ClientDisconnectedContext) context).getReconnector());
                    }
                })
                .simpleAuth().username(d.deviceKey()).password(d.secret().getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth()
                .buildAsync();
    }

    /** 每次连接（含自动重连）都重新订阅业务回执，避免 broker 丢失会话后静默失去订阅。 */
    private CompletableFuture<Void> subscribeForAcks(Mqtt5AsyncClient client, String topic, String deviceKey,
                                                      Consumer<String> onAck) {
        return client.subscribeWith().topicFilter(topic).qos(MqttQos.AT_MOST_ONCE)
                .callback(publish -> ApplicationAck.id(publish.getPayloadAsBytes()).ifPresentOrElse(onAck,
                        () -> log.debug("Ignoring malformed platform ack for device {}", deviceKey)))
                .send().thenApply(ack -> {
                    requireGranted(ack);
                    return null;
                });
    }

    /** 每次连接（含自动重连）都订阅指令下行 topic（QoS 1）；订阅失败只记 WARN，不影响上报。 */
    private void subscribeForCommands(Mqtt5AsyncClient client, DeviceCredentials d, CommandHandler commands) {
        String topic = "conduit/%s/%s/down/service".formatted(d.productKey(), d.deviceKey());
        client.subscribeWith().topicFilter(topic).qos(MqttQos.AT_LEAST_ONCE)
                .callback(publish -> commands.onCommand(client, publish.getPayloadAsBytes()))
                .send().whenComplete((ack, error) -> {
                    if (error != null) {
                        log.warn("Device {} could not subscribe to commands: {}", d.deviceKey(), error.getMessage());
                    } else if (ack.getReasonCodes().stream().anyMatch(Mqtt5SubAckReasonCode::isError)) {
                        log.warn("Device {} command subscription rejected: {}", d.deviceKey(), ack.getReasonCodes());
                    }
                });
    }

    /** 每次连接（含重连）都订阅影子下行 topic（QoS 1），订阅成功后发 get 请求平台补发期望文档；失败只记 WARN。 */
    private void subscribeForShadow(Mqtt5AsyncClient client, DeviceCredentials d, ShadowHandler shadow) {
        String topic = "conduit/%s/%s/down/shadow".formatted(d.productKey(), d.deviceKey());
        client.subscribeWith().topicFilter(topic).qos(MqttQos.AT_LEAST_ONCE)
                .callback(publish -> shadow.onShadow(client, publish.getPayloadAsBytes()))
                .send().whenComplete((ack, error) -> {
                    if (error != null) {
                        log.warn("Device {} could not subscribe to shadow: {}", d.deviceKey(), error.getMessage());
                    } else if (ack.getReasonCodes().stream().anyMatch(Mqtt5SubAckReasonCode::isError)) {
                        log.warn("Device {} shadow subscription rejected: {}", d.deviceKey(), ack.getReasonCodes());
                    } else {
                        shadow.requestCurrent(client);
                    }
                });
    }

    /** 每次连接（含重连）都订阅在线轮换下行 topic（QoS 1）；订阅失败只记 WARN，不影响上报。 */
    private void subscribeForCredentials(Mqtt5AsyncClient client, DeviceCredentials d, CredentialHandler credentials) {
        String topic = "conduit/%s/%s/down/credential".formatted(d.productKey(), d.deviceKey());
        client.subscribeWith().topicFilter(topic).qos(MqttQos.AT_LEAST_ONCE)
                .callback(publish -> credentials.onCredential(client, publish.getPayloadAsBytes()))
                .send().whenComplete((ack, error) -> {
                    if (error != null) {
                        log.warn("Device {} could not subscribe to credential rotation: {}", d.deviceKey(),
                                error.getMessage());
                    } else if (ack.getReasonCodes().stream().anyMatch(Mqtt5SubAckReasonCode::isError)) {
                        log.warn("Device {} credential subscription rejected: {}", d.deviceKey(), ack.getReasonCodes());
                    }
                });
    }

    /**
     * 每次连接（含重连、升级后的重启）都订阅 OTA 下行 topic（QoS 1），订阅完成后上报一次当前固件版本（inform）；
     * 订阅失败只记 WARN，仍上报版本。
     */
    private void subscribeForOta(Mqtt5AsyncClient client, DeviceCredentials d, OtaHandler ota) {
        String topic = "conduit/%s/%s/down/ota".formatted(d.productKey(), d.deviceKey());
        client.subscribeWith().topicFilter(topic).qos(MqttQos.AT_LEAST_ONCE)
                .callback(publish -> ota.onOta(client, publish.getPayloadAsBytes()))
                .send().whenComplete((ack, error) -> {
                    if (error != null) {
                        log.warn("Device {} could not subscribe to OTA: {}", d.deviceKey(), error.getMessage());
                    } else if (ack.getReasonCodes().stream().anyMatch(Mqtt5SubAckReasonCode::isError)) {
                        log.warn("Device {} OTA subscription rejected: {}", d.deviceKey(), ack.getReasonCodes());
                    }
                    ota.inform(client);
                });
    }

    /**
     * 「间歇在线」设备的上下线：每 5 秒按 {@link IntermittentSchedule} 对账一次，应离线而在线则干净断开
     * （并停止上报），应在线而离线则重新连接（连接监听器会重订阅并发 get）。
     */
    private void scheduleIntermittent(ScheduledExecutorService scheduler, Mqtt5AsyncClient client,
                                      DeviceCredentials d, AtomicBoolean offline, CredentialHandler credential) {
        AtomicBoolean busy = new AtomicBoolean();
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                boolean wantOnline = onlinePolicy.test(d.deviceKey(), System.currentTimeMillis());
                if (wantOnline != offline.get() || !busy.compareAndSet(false, true)) {
                    return;
                }
                if (wantOnline) {
                    log.info("Intermittent device {} going online", d.deviceKey());
                    credential.connect(client)
                            .whenComplete((ack, error) -> {
                                if (error == null) {
                                    offline.set(false);
                                } else {
                                    log.warn("Intermittent device {} cannot reconnect, will retry: {}",
                                            d.deviceKey(), error.getMessage());
                                }
                                busy.set(false);
                            });
                } else {
                    log.info("Intermittent device {} going offline", d.deviceKey());
                    offline.set(true);
                    disconnectQuietly(client);
                    busy.set(false);
                }
            } catch (RuntimeException e) {
                busy.set(false);
                log.warn("Intermittent schedule failed for {}", d.deviceKey(), e);
            }
        }, intermittentCheckMillis, intermittentCheckMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * 一台设备的影子处理：收到文档立即按版本规则应用（保持到达顺序），响应延迟 200～800 ms 后以 QoS 1
     * 发到 up/shadow；上线时发 get。
     */
    private final class ShadowHandler {
        private final ScheduledExecutorService scheduler;
        private final SimulatedDevice device;
        private final ShadowResponder responder;

        ShadowHandler(ScheduledExecutorService scheduler, SimulatedDevice device, ShadowResponder responder) {
            this.scheduler = scheduler;
            this.device = device;
            this.responder = responder;
        }

        private String topic() {
            DeviceCredentials d = device.credentials();
            return "conduit/%s/%s/up/shadow".formatted(d.productKey(), d.deviceKey());
        }

        /** 收到一份期望文档；调度器已关闭（模拟结束）时忽略。 */
        void onShadow(Mqtt5AsyncClient client, byte[] payload) {
            try {
                responder.handle(payload, device.overrides()).ifPresent(response -> {
                    log.debug("Replying to shadow: deviceKey={} bytes={}", device.credentials().deviceKey(),
                            response.length);
                    try {
                        scheduler.schedule(() -> publish(client, device.credentials().deviceKey(), topic(), response),
                                responder.replyDelayMillis(), TimeUnit.MILLISECONDS);
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        log.debug("Scheduler closed, dropping shadow reply for {}", device.credentials().deviceKey());
                    }
                });
            } catch (RuntimeException e) {
                log.warn("Shadow handling failed for {}", device.credentials().deviceKey(), e);
            }
        }

        /** 上线后请求平台补发当前期望文档。 */
        void requestCurrent(Mqtt5AsyncClient client) {
            publish(client, device.credentials().deviceKey(), topic(), ShadowResponder.getRequest());
        }
    }

    /**
     * 一台设备的在线轮换处理（V0.4-B）：收到下发后延迟 200～800 ms 交给 {@link CredentialResponder}，确认以 QoS 1
     * 发到 up/credential，PUBACK 后断开并改用新密钥重连；新密钥被拒则回退当前密钥，之后按重试间隔再试。
     * 同时负责选择每次连接使用的口令（初次连接、间歇上线、自动重连、主动换密钥重连都经此）。
     */
    private final class CredentialHandler {
        private final ScheduledExecutorService scheduler;
        private final SimulatedDevice device;
        private final CredentialResponder responder;
        /** 最近一次连接尝试使用的口令，用于判断「用新密钥连上 / 被拒」。 */
        private final AtomicReference<String> lastUsed = new AtomicReference<>();
        /** 主动换密钥重连进行中。 */
        private final AtomicBoolean cycling = new AtomicBoolean();

        CredentialHandler(ScheduledExecutorService scheduler, SimulatedDevice device, CredentialResponder responder) {
            this.scheduler = scheduler;
            this.device = device;
            this.responder = responder;
            this.lastUsed.set(device.credentials().secret());
        }

        private String choosePassword() {
            String password = responder.nextPassword(System.currentTimeMillis());
            lastUsed.set(password);
            return password;
        }

        /** 以本次应使用的口令发起连接（保留持久会话）。 */
        CompletableFuture<Mqtt5ConnAck> connect(Mqtt5AsyncClient client) {
            return client.connectWith().cleanStart(false).sessionExpiryInterval(SESSION_EXPIRY_SECONDS)
                    .simpleAuth().username(device.credentials().deviceKey())
                    .password(choosePassword().getBytes(StandardCharsets.UTF_8)).applySimpleAuth().send();
        }

        /** 连上了：若用的是新密钥，设备把它变为当前密钥并删除旧密钥。 */
        void onConnected() {
            responder.connected(lastUsed.get());
        }

        /** 连接被平台拒绝（CONNACK 非成功）：若用的是新密钥则记下，回退当前密钥。 */
        void onConnectionRefused() {
            responder.rejected(lastUsed.get(), System.currentTimeMillis());
        }

        /** 自动重连前为重连选择口令。 */
        void applyToReconnect(Mqtt5ClientReconnector reconnector) {
            reconnector.connectWith().cleanStart(false).sessionExpiryInterval(SESSION_EXPIRY_SECONDS)
                    .simpleAuth().username(device.credentials().deviceKey())
                    .password(choosePassword().getBytes(StandardCharsets.UTF_8)).applySimpleAuth().applyConnect();
        }

        /** 收到一条下发；调度器已关闭（模拟结束）时忽略。 */
        void onCredential(Mqtt5AsyncClient client, byte[] payload) {
            DeviceCredentials d = device.credentials();
            String topic = "conduit/%s/%s/up/credential".formatted(d.productKey(), d.deviceKey());
            try {
                scheduler.schedule(() -> {
                    try {
                        responder.handle(payload, System.currentTimeMillis()).ifPresent(ack -> {
                            log.debug("Replying to credential rotation: deviceKey={} bytes={}", d.deviceKey(),
                                    ack.length);
                            client.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE).payload(ack).send()
                                    .whenComplete((result, error) -> {
                                        String problem = error != null ? String.valueOf(error.getMessage())
                                                : problemOf(result);
                                        if (problem != null) {
                                            log.warn("Credential ack failed for {}: {}", d.deviceKey(), problem);
                                        }
                                        cycleIfNeeded(client, new AtomicBoolean());
                                    });
                        });
                    } catch (RuntimeException e) {
                        log.warn("Credential handling failed for {}", d.deviceKey(), e);
                    }
                }, responder.replyDelayMillis(), TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                log.debug("Scheduler closed, dropping credential message for {}", d.deviceKey());
            }
        }

        /**
         * 有未生效的新密钥、本次连接没有用它、且已到重试时间时，断开并用新密钥重连；
         * 设备此刻按作息离线（offline）或已有换密钥重连在进行则什么也不做。
         */
        void cycleIfNeeded(Mqtt5AsyncClient client, AtomicBoolean offline) {
            try {
                if (offline.get() || !responder.shouldSwitch(lastUsed.get(), System.currentTimeMillis())
                        || !cycling.compareAndSet(false, true)) {
                    return;
                }
                log.info("Device {} reconnecting with the rotated secret", device.credentials().deviceKey());
                client.disconnect().whenComplete((ignored, error) -> reconnect(client));
            } catch (RuntimeException e) {
                cycling.set(false);
                log.warn("Credential reconnect failed for {}", device.credentials().deviceKey(), e);
            }
        }

        /** 断开之后重新连接：失败（含新密钥被拒）时若自动重连已接手则交给它，否则 1 秒后用回退的口令再连。 */
        private void reconnect(Mqtt5AsyncClient client) {
            try {
                if (client.getState().isConnectedOrReconnect()) {
                    cycling.set(false);
                    return;
                }
                connect(client).whenComplete((ack, error) -> {
                    if (error == null) {
                        cycling.set(false);
                        return;
                    }
                    if (error instanceof Mqtt5ConnAckException || error.getCause() instanceof Mqtt5ConnAckException) {
                        onConnectionRefused();
                    }
                    if (client.getState().isConnectedOrReconnect()) {
                        cycling.set(false);
                        return;
                    }
                    try {
                        scheduler.schedule(() -> reconnect(client), 1, TimeUnit.SECONDS);
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        cycling.set(false);
                    }
                });
            } catch (RuntimeException e) {
                cycling.set(false);
                log.warn("Credential reconnect failed for {}", device.credentials().deviceKey(), e);
            }
        }
    }

    /**
     * 一台设备的 OTA 处理（V0.4-C）：收到通知后在 OTA 线程池里交给 {@link OtaResponder}（同步下载、校验），
     * 进度报文以 QoS 1 依序发到 up/ota、相邻两条间隔 {@link #OTA_STEP_MILLIS}；安装成功时等 {@link #OTA_INSTALL_MILLIS}
     * 后断开（模拟重启），{@link #OTA_RESTART_MILLIS} 后以新版本重连，连上后由连接监听器发 inform。
     * 通知含下载令牌，不记录载荷。
     */
    private final class OtaHandler {
        private final java.util.concurrent.ExecutorService executor;
        private final SimulatedDevice device;
        private final CredentialHandler credential;
        private final OtaResponder responder;

        OtaHandler(java.util.concurrent.ExecutorService executor, SimulatedDevice device,
                   CredentialHandler credential, OtaResponder responder) {
            this.executor = executor;
            this.device = device;
            this.credential = credential;
            this.responder = responder;
        }

        private String topic() {
            DeviceCredentials d = device.credentials();
            return "conduit/%s/%s/up/ota".formatted(d.productKey(), d.deviceKey());
        }

        /** 上报当前固件版本。 */
        void inform(Mqtt5AsyncClient client) {
            publish(client, device.credentials().deviceKey(), topic(), responder.inform());
        }

        /** 收到一条升级通知；线程池已关闭（模拟结束）时忽略。 */
        void onOta(Mqtt5AsyncClient client, byte[] payload) {
            try {
                executor.execute(() -> run(client, payload));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                log.debug("OTA executor closed, dropping notification for {}", device.credentials().deviceKey());
            }
        }

        /** 处理通知、依序发出进度；安装成功时模拟安装耗时、断开重启并以新版本重连。 */
        private void run(Mqtt5AsyncClient client, byte[] payload) {
            String deviceKey = device.credentials().deviceKey();
            try {
                List<byte[]> messages = responder.handle(payload, System.currentTimeMillis());
                for (int i = 0; i < messages.size(); i++) {
                    if (i > 0) {
                        Thread.sleep(OTA_STEP_MILLIS);
                    }
                    publish(client, deviceKey, topic(), messages.get(i));
                }
                String version = responder.pendingVersion();
                if (version == null) {
                    return;
                }
                Thread.sleep(OTA_INSTALL_MILLIS);
                log.info("Device {} installed firmware {}, restarting", deviceKey, version);
                responder.installed(version);
                try {
                    client.disconnect().get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                    log.debug("Device {} disconnect before restart failed: {}", deviceKey, e.getMessage());
                }
                Thread.sleep(OTA_RESTART_MILLIS);
                reconnect(client);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                log.warn("OTA handling failed for {}", deviceKey, e);
            }
        }

        /** 重启后重连，失败每秒重试，最多 30 次；自动重连已接手（或已连上）即停止。 */
        private void reconnect(Mqtt5AsyncClient client) throws InterruptedException {
            for (int attempt = 1; attempt <= 30; attempt++) {
                if (client.getState().isConnectedOrReconnect()) {
                    return;
                }
                try {
                    credential.connect(client).get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    return;
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException
                         | RuntimeException e) {
                    log.debug("Device {} reconnect after firmware restart failed (attempt {}): {}",
                            device.credentials().deviceKey(), attempt, e.getMessage());
                }
                Thread.sleep(1_000);
            }
            log.warn("Device {} could not reconnect after the firmware restart", device.credentials().deviceKey());
        }
    }

    /**
     * 一台设备的指令处理：收到下发后在调度器上延迟 200～800 ms 交给 {@link CommandResponder}，
     * 有回执则用同一个客户端以 QoS 1 发到 up/reply。
     */
    private final class CommandHandler {
        private final ScheduledExecutorService scheduler;
        private final SimulatedDevice device;
        private final CommandResponder responder;

        CommandHandler(ScheduledExecutorService scheduler, SimulatedDevice device, CommandResponder responder) {
            this.scheduler = scheduler;
            this.device = device;
            this.responder = responder;
        }

        /** 收到一条下发；调度器已关闭（模拟结束）时忽略。 */
        void onCommand(Mqtt5AsyncClient client, byte[] payload) {
            DeviceCredentials d = device.credentials();
            String replyTopic = "conduit/%s/%s/up/reply".formatted(d.productKey(), d.deviceKey());
            try {
                scheduler.schedule(() -> {
                    try {
                        responder.handle(device.productName(), payload, device.overrides()).ifPresent(reply -> {
                            log.debug("Replying to command: deviceKey={} bytes={}", d.deviceKey(), reply.length);
                            publish(client, d.deviceKey(), replyTopic, reply);
                        });
                    } catch (RuntimeException e) {
                        log.warn("Command handling failed for {}", d.deviceKey(), e);
                    }
                }, responder.replyDelayMillis(), TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.RejectedExecutionException e) {
                log.debug("Scheduler closed, dropping command for {}", d.deviceKey());
            }
        }
    }

    /** 任一 SUBACK 错误码都视为订阅失败。 */
    private static void requireGranted(Mqtt5SubAck ack) {
        if (ack.getReasonCodes().stream().anyMatch(Mqtt5SubAckReasonCode::isError)) {
            throw new IllegalStateException("MQTT ack subscription rejected: " + ack.getReasonCodes());
        }
    }

    /** 断开客户端；对从未连上的客户端也会停止其自动重连循环。断开本身的失败只记日志。 */
    private static void disconnectQuietly(Mqtt5AsyncClient client) {
        try {
            client.disconnect().join();
        } catch (RuntimeException e) {
            log.debug("Disconnect failed: {}", e.getMessage());
        }
    }

    /** 以 QoS1 发起一次上报；失败不删除待确认副本，由业务回执超时任务再次发送。 */
    private void publish(Mqtt5AsyncClient client, String deviceKey, String topic, byte[] payload) {
        client.publishWith().topic(topic).qos(MqttQos.AT_LEAST_ONCE).payload(payload).send()
                .whenComplete((result, error) -> {
                    String problem = error != null ? String.valueOf(error.getMessage()) : problemOf(result);
                    if (problem != null) {
                        log.warn("Publish attempt failed for {}: {}; pending message will be retried after {} ms",
                                deviceKey, problem, ackTimeout.toMillis());
                    }
                });
    }

    /** 从发布结果中提取失败原因；成功（含 result 为 null）返回 null。 */
    private static String problemOf(Mqtt5PublishResult result) {
        if (result == null) {
            return null;
        }
        if (result.getError().isPresent()) {
            return String.valueOf(result.getError().get().getMessage());
        }
        if (result instanceof Mqtt5PublishResult.Mqtt5Qos1Result qos1) {
            Mqtt5PubAck ack = qos1.getPubAck();
            if (ack.getReasonCode().isError()) {
                return "PUBACK " + ack.getReasonCode();
            }
        }
        return null;
    }
}
