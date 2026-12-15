package dev.conduit.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.hivemq.client.mqtt.mqtt5.exceptions.Mqtt5ConnAckException;
import com.hivemq.client.mqtt.mqtt5.message.connect.connack.Mqtt5ConnAckReasonCode;
import dev.conduit.common.bus.BusSlots;
import dev.conduit.simulator.ConduitApiClient;
import dev.conduit.simulator.DeviceCredentials;
import dev.conduit.simulator.PayloadFormat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 可靠性端到端测试（V0.2-R spec 第 4 节，transport 多活 spec 第 9 节）：在独立临时环境中，3 个 transport 按身份池多活
 * （初始 K = 16），10 台设备 × 50 条 QoS1 上报的发送中途分别
 * ①强制结束 server 数秒后重启；②强制结束任一 transport；③3 个 transport 都结束、设备继续上报约 20 秒后重启；
 * ④重启 EMQX 容器（带 id 的可靠设备，靠设备重发不丢）；⑤可靠上报期间强杀 EMQX 后原地启动；
 * ⑥从 1 个实例扩到 3 个（每台 200 条，使负载覆盖整个迁移）；⑦从 3 个缩到 1 个（正常停止）；⑧同时强制结束 2 个；
 * ⑨把 K 从 16 调到 32（K 只增不减，排在其后）；场景 10 指令往返、场景 12 在线轮换密钥（轮换期间强杀 transport）、
 * 场景 13 OTA 固件升级（收到通知后强杀 transport）。
 * 另有场景 0：设备凭据连只供 transport 使用的内部监听器必须被拒（验证 EMQX 回调确实带上 X-Conduit-Listener）。
 * V0.5-A 起环境有 2 个 server（都开规则运行时与副作用探针），另有三个规则运行时场景：场景 14 负载下强杀持有流较多的 server、
 * 场景 15 负载下把流条数 S 从 16 扩到 32、场景 16 从旧单流升级；三者另断言自检计数与入库守恒、探针副作用无重复无遗漏、
 * 最终全部流都有持有者。V0.5-B 另有场景 17（Order 16）：负载下阈值告警（N = 0）的开启与恢复在强杀持有设备所在流的 server、接手者从存档重放之后仍恰好一次。
 * V0.4-D 另有场景 18（Order 13）：网关代 20 台子设备批量上报，负载中强杀 transport 与持有子设备流较多的 server，
 * 按子设备守恒，断开网关后子设备全部离线。
 * 场景 16 会删除布局与全部上行流、清空规则运行时表，必须排在最后（Order 17）。共 18 个场景。
 * 每个场景断言：InfluxDB 中该产品恰好为发送总数、死信流中没有该产品、消费组 conduit-server 在全部上行流上没有待确认消息；
 * 最后等到全部身份都有运行中的实例持有、各实例持有数相差不超过 1。结束时删除所建产品与设备。
 * 每个场景开始前把 server 与 3 个 transport 恢复运行并等分配收敛，所以场景之间互不依赖（K 除外，见场景 9）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(OrderAnnotation.class)
class ReliabilityE2EIT {

    private static final Logger log = LoggerFactory.getLogger(ReliabilityE2EIT.class);
    static final int DEVICES = 10;
    static final int MESSAGES_PER_DEVICE = 50;
    static final Duration INTERVAL = Duration.ofMillis(500);
    /**
     * 场景 6 每台设备的条数：200 × 500ms ≈ 100 秒。1 扩到 3 的迁移约需 40～70 秒（新实例启动、成员数稳定 10 秒、
     * 每 2 秒让出一个身份共 10～11 个），默认的 50 条（25 秒）会在迁移完成前发完。
     */
    static final int SCALE_OUT_MESSAGES_PER_DEVICE = 200;
    static final Duration REBALANCE_TIMEOUT = E2eEnvironment.REBALANCE_TIMEOUT;

    /** 规则运行时场景每台设备的条数：250 × 500ms ≈ 125 秒，覆盖强杀后租约过期（30 秒）与接手；每台 2 行探针副作用。 */
    static final int RUNTIME_MESSAGES_PER_DEVICE = 250;
    /** 扩容场景每台设备的条数：300 × 500ms ≈ 150 秒，覆盖封口 grace（30 秒）与逐流交接；每台 3 行探针副作用。 */
    static final int SCALE_MESSAGES_PER_DEVICE = 300;
    /** 网关场景的子设备台数（每批 1 个条目 / 台）。 */
    static final int GATEWAY_CHILDREN = 20;
    /**
     * 网关场景的批数：240 × 500ms ≈ 120 秒，覆盖强杀 transport 后身份接手（约 15～20 秒）与强杀、重启 server（约 30～60 秒）。
     */
    static final int GATEWAY_BATCHES = 240;
    /** 副作用探针处理器的步长（与 server 的 EffectProbeProcessor.STEP 一致）。 */
    static final int PROBE_STEP = 100;
    /** 等待规则运行时收敛（全部流有持有者）、自检计数追上入库的上限。 */
    static final Duration RUNTIME_TIMEOUT = Duration.ofMinutes(2);
    /** e2e 中 server 的封口等待（未覆盖 conduit.bus.seal-grace，即缺省 30 秒）。 */
    static final Duration SEAL_GRACE = Duration.ofSeconds(30);

    /** 场景注入的故障。 */
    @FunctionalInterface
    interface Fault {
        void inject() throws Exception;
    }

    /** 入库三项断言通过之后的额外检查（规则运行时场景用）：参数为本场景的设备 Key 与发送总数。 */
    @FunctionalInterface
    interface Verifier {
        void verify(List<String> deviceKeys, long total) throws Exception;
    }

    E2eEnvironment env;

    @BeforeAll
    void setUpEnvironment() throws Exception {
        env = E2eEnvironment.start();
    }

    @AfterAll
    void tearDownEnvironment() {
        if (env != null) {
            env.close();
        }
    }

    /** 每个场景开始前确保 server 与 3 个 transport 都在运行且身份分配已收敛（上个场景可能留下被结束或停止的进程）。 */
    @BeforeEach
    void everyProcessIsRunning() throws Exception {
        env.ensureRunning();
    }

    /**
     * 场景 0：同一台设备连设备监听器成功、连内部监听器被拒（NOT_AUTHORIZED）。
     * MqttAuthIT 只验证了 server 见到请求头后会拒绝；这里在真实 EMQX 上验证内部监听器的鉴权链确实带上了该请求头，
     * 防止模板改动漏掉它而让设备进入信箱与队列放宽的 transport zone。
     */
    @Test
    @Order(0)
    void devicesAreRejectedOnTheInternalListener() throws Exception {
        try (ConduitApiClient api = env.api()) {
            String productKey = api.findOrCreateProduct("e2e 内部监听器隔离 电表", "standard-json");
            try {
                DeviceCredentials d = api.createDevice(productKey, "e2e 内部监听器隔离 电表01");
                Mqtt5BlockingClient onDevicePort = deviceClient(d, env.mqttPort());
                onDevicePort.connect();
                onDevicePort.disconnect();

                assertThatThrownBy(() -> deviceClient(d, env.mqttInternalPort()).connect())
                        .isInstanceOfSatisfying(Mqtt5ConnAckException.class, e -> assertThat(
                                e.getMqttMessage().getReasonCode()).isEqualTo(Mqtt5ConnAckReasonCode.NOT_AUTHORIZED));
            } finally {
                cleanUp(api, productKey);
            }
        }
    }

    /** 用设备自己的凭据（clientId = 用户名 = deviceKey）建一个连指定端口的阻塞客户端。 */
    private Mqtt5BlockingClient deviceClient(DeviceCredentials d, int port) {
        return MqttClient.builder().useMqttVersion5().identifier(d.deviceKey())
                .serverHost(env.mqttHost()).serverPort(port)
                .simpleAuth().username(d.deviceKey()).password(d.secret().getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth()
                .buildBlocking();
    }

    /** 场景 1：发送中途强制结束 server，3 秒后重启，数据一条不丢。 */
    @Test
    @Order(1)
    void killingTheServerMidStreamLosesNothing() throws Exception {
        runScenario(1, () -> {
            env.killServer();
            Thread.sleep(3_000);
            env.startServer();
        });
    }

    /**
     * 场景 2：强制结束任一 transport（固定取 transport-a），它的身份在租约过期（15 秒）后由另外两个实例接管，
     * 期间落给这些身份的消息排在 EMQX 会话队列里、接管后补发，数据一条不丢。
     */
    @Test
    @Order(2)
    void killingAnyTransportLetsTheOthersTakeOverItsIdentities() throws Exception {
        runScenario(2, () -> {
            env.killTransport(0);
            env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            assertThat(env.heldByInstance()).as("the survivors hold every identity")
                    .containsOnlyKeys("transport-b", "transport-c");
        });
    }

    /** 场景 3：3 个 transport 都被结束约 20 秒，由 EMQX 内存持久会话的 mqueue 缓存消息，重启后重新分配身份并补齐。 */
    @Test
    @Order(3)
    void killingEveryTransportIsCoveredByTheSessionQueue() throws Exception {
        runScenario(3, () -> {
            env.killTransports();
            Thread.sleep(20_000);
            env.startTransports();
            env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
        });
    }

    /**
     * 场景 4：重启 EMQX 容器。内存持久会话不保留未投递消息，所以本场景用带 id 的可靠上报设备——
     * 不丢由设备侧重发保证，而不是由 broker 的持久化保证（磁盘持久会话已于 2026-10-28 关闭）。
     * 不带 id 的设备在本场景下会丢消息，这是设备接入契约中明确声明的缺口。
     */
    @Test
    @Order(4)
    void restartingEmqxIsCoveredByReliableDeviceRetransmission() throws Exception {
        runReliableScenario(4, () -> {
            env.restartEmqx();
            env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
        });
    }

    /** 场景 5：强杀 broker 会丢失其内存消息，但设备未收到业务回执时原样重发，最终仍恰好入库 500 条。 */
    @Test
    @Order(5)
    void reliableDevicesCoverAnEmqxProcessKill() throws Exception {
        runReliableScenario(5, () -> {
            env.killEmqxAndRestart();
            env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
        });
    }

    /**
     * 场景 6：负载下从 1 个实例扩到 3 个。先正常停止 transport-b / -c，等 transport-a 独占全部 16 个身份；
     * 发送中途启动两者，transport-a 在成员列表不变 10 秒后每 2 秒让出一个身份，
     * 直到三者按精确配额持有 6 / 5 / 5（哪个实例多持 1 个由实例 id 的字典序决定，重启后 id 会变）。
     * 被让出的身份先断开、会话留在 EMQX 排队，接手者以同一 clientId 接管会话后补发，数据一条不丢。
     * 迁移约需 40～70 秒，所以本场景每台发 {@value #SCALE_OUT_MESSAGES_PER_DEVICE} 条（约 100 秒），
     * 并断言迁移完成时设备仍在发送，保证整个迁移过程都在负载之下。
     */
    @Test
    @Order(6)
    void scalingOutFromOneToThreeUnderLoadLosesNothing() throws Exception {
        env.stopTransport(1);
        env.stopTransport(2);
        env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
        assertThat(env.heldByInstance()).as("one instance holds every identity before scaling out")
                .isEqualTo(Map.of("transport-a", env.poolSize()));
        runScenario(6, SCALE_OUT_MESSAGES_PER_DEVICE, true, () -> {
            env.startTransport(1);
            env.startTransport(2);
            env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            assertThat(env.heldByInstance()).as("every instance holds a share after scaling out")
                    .containsOnlyKeys(E2eEnvironment.TRANSPORT_NAMES.toArray(String[]::new));
        });
    }

    /**
     * 场景 7：负载下从 3 个实例缩到 1 个。依次正常停止 transport-b / -c（SIGTERM）：它们停止时释放租约、离开成员集合，
     * transport-a 下一次检查即接手全部身份，不必等租约过期；数据一条不丢。
     */
    @Test
    @Order(7)
    void scalingInFromThreeToOneUnderLoadLosesNothing() throws Exception {
        runScenario(7, () -> {
            env.stopTransport(1);
            env.stopTransport(2);
            env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            assertThat(env.heldByInstance()).as("the remaining instance holds every identity")
                    .isEqualTo(Map.of("transport-a", env.poolSize()));
        });
    }

    /**
     * 场景 8：同时强制结束 2 个 transport（transport-b / -c，相隔不到 1 秒）。两者的租约与心跳约 15 秒后过期，
     * transport-a 随即接手它们的全部身份；期间的消息排在会话队列里，接管后补发，数据一条不丢。
     */
    @Test
    @Order(8)
    void killingTwoTransportsAtOnceLeavesTheLastOneHoldingEverything() throws Exception {
        runScenario(8, () -> {
            env.killTransport(1);
            env.killTransport(2);
            env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            assertThat(env.heldByInstance()).as("the survivor holds every identity")
                    .isEqualTo(Map.of("transport-a", env.poolSize()));
        });
    }

    /**
     * 场景 9：负载下把身份池 K 从 16 调到 32（直接写 Redis 键）。各实例 2 秒内读到新 K，精确配额变为 11 / 11 / 10，
     * 各自抢占新身份 16～31 并以共享订阅加入同一分组；数据一条不丢。
     * K 只增不减，所以本场景排在最后：之后的场景（若有）按 Redis 中的当前 K 判断分配是否收敛。
     */
    @Test
    @Order(9)
    void raisingThePoolSizeUnderLoadLosesNothing() throws Exception {
        assertThat(env.poolSize()).as("the pool still has its initial size").isEqualTo(E2eEnvironment.INITIAL_POOL_SIZE);
        int raised = E2eEnvironment.INITIAL_POOL_SIZE * 2;
        runScenario(9, MESSAGES_PER_DEVICE, true, () -> {
            env.setPoolSize(raised);
            env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            assertThat(env.heldByInstance().values().stream().mapToInt(Integer::intValue).sum())
                    .as("identities held after raising the pool size").isEqualTo(raised);
        });
    }

    /**
     * 场景 10：指令往返。产品定义无参数服务 ping（超时 60 秒），1 台会响应的设备在线；串行下发 20 条，
     * 第 5 条发出后强杀 transport-0（可能正持有未确认的下行条目，由别的实例空闲 30 秒后认领并重发，指令超时 60 秒内仍能送达）；
     * 每条等到终态（最多 75 秒）。断言 20 条全部 SUCCEEDED，设备侧每个 id 恰好执行 1 次（重复投递被设备按 id 去重）。
     * 结束时把被杀的 transport 重新启动，使环境恢复 3 个实例。
     */
    @Test
    @Order(10)
    void scenario10CommandRoundTripSurvivesTransportKill() throws Exception {
        int total = 20;
        try (ConduitApiClient api = env.api()) {
            String productKey = api.findOrCreateProduct("e2e 场景 10 电表 "
                    + Long.toString(System.currentTimeMillis() % 1_000_000, 36), "standard-json");
            CommandE2eDevice device = null;
            try {
                api.createService(productKey, "{\"identifier\":\"ping\",\"name\":\"探活\","
                        + "\"description\":\"e2e 指令往返\",\"inputParams\":[],\"timeoutSeconds\":60}");
                DeviceCredentials creds = api.createDevice(productKey, "e2e 场景10 电表01");
                device = new CommandE2eDevice(env.mqttHost(), env.mqttPort(), creds);
                device.connect();
                // 指令只发给在线设备：在线状态由 EMQX 上线事件经流水线写入，等 server 看到为止
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                        .untilAsserted(() -> assertThat(api.isDeviceOnline(creds.deviceKey())).isTrue());

                List<String> ids = new ArrayList<>();
                Map<String, Long> issuedAt = new HashMap<>();
                List<String> latencies = new ArrayList<>();
                // 1～5 条串行；6～10 条背靠背集中下发后立即强杀，使被杀的 transport 更可能正持有在途下行条目；11～20 条串行
                for (int i = 1; i <= 5; i++) {
                    issueAndAwait(api, creds.deviceKey(), i, ids, issuedAt, latencies);
                }
                List<String> burst = new ArrayList<>();
                for (int i = 6; i <= 10; i++) {
                    String id = api.issueCommand(creds.deviceKey(), "ping", "{}");
                    ids.add(id);
                    burst.add(id);
                    issuedAt.put(id, System.nanoTime());
                }
                log.info("Scenario 10: killing transport 0 right after the burst of commands #6-#10");
                env.killTransport(0);
                for (int i = 0; i < burst.size(); i++) {
                    String id = burst.get(i);
                    String status = awaitTerminal(api, creds.deviceKey(), id);
                    recordLatency(i + 6, id, status, issuedAt, latencies);
                }
                for (int i = 11; i <= total; i++) {
                    issueAndAwait(api, creds.deviceKey(), i, ids, issuedAt, latencies);
                }

                Map<String, Integer> executions = device.executions();
                assertThat(executions).as("device executions per command id").hasSize(total)
                        .containsOnlyKeys(ids);
                assertThat(executions.values()).as("every command executed exactly once").containsOnly(1);
                log.info("Scenario 10: duplicates received by the device = {}; issue->terminal latencies: {}",
                        device.duplicatesReceived(), latencies);

                // 若场景在此之前失败，下个场景的 @BeforeEach ensureRunning 会把 transport 恢复
                env.startTransport(0);
                env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            } finally {
                if (device != null) {
                    device.close();
                }
                cleanUp(api, productKey);
            }
        }
    }

    /**
     * 场景 12：在线轮换密钥（V0.4-B）。一台会处理轮换协议的可靠上报设备（带 id，持续上报 120 条）在线，对它发起轮换后
     * 立即强杀 transport-0（可能正持有未确认的下行条目，空闲 30 秒后由别的实例认领重发，MQTT 过期 60 秒内仍能送达）。
     * 断言：轮换 COMPLETED（设备用新密钥连上，平台提升新密钥）；旧密钥此后连接被拒；新密钥可连；
     * 期间上报计数守恒（InfluxDB 恰好 120 点、无死信、无待确认）。结束时恢复被杀的 transport。
     */
    @Test
    @Order(11)
    void scenario12CredentialRotationSurvivesTransportKill() throws Exception {
        int total = 120;
        try (ConduitApiClient api = env.api()) {
            String productKey = api.findOrCreateProduct("e2e 场景 12 电表 "
                    + Long.toString(System.currentTimeMillis() % 1_000_000, 36), "standard-json");
            CredentialE2eDevice device = null;
            Thread sender = null;
            try {
                DeviceCredentials creds = api.createDevice(productKey, "e2e 场景12 电表01");
                String oldSecret = creds.secret();
                CredentialE2eDevice d = new CredentialE2eDevice(env.mqttHost(), env.mqttPort(), creds);
                device = d;
                AtomicInteger acknowledged = new AtomicInteger();
                CompletableFuture<Void> sending = new CompletableFuture<>();
                sender = Thread.ofPlatform().name("e2e-scenario12-sender").daemon().start(() -> {
                    try {
                        String topic = "conduit/%s/%s/up/property".formatted(d.productKey(), d.deviceKey());
                        long lastTs = 0;
                        long next = System.currentTimeMillis();
                        for (int seq = 1; seq <= total; seq++) {
                            long ts = Math.max(System.currentTimeMillis(), lastTs + 1);
                            lastTs = ts;
                            String id = d.deviceKey() + "-" + seq;
                            Map<String, Object> params = new LinkedHashMap<>();
                            params.put("Ua", 220 + seq / 100.0);
                            d.publishUntilPlatformAcked(topic, id,
                                    dev.conduit.simulator.PayloadFormat.STANDARD.encode(id, ts, params), () -> false);
                            acknowledged.incrementAndGet();
                            next += INTERVAL.toMillis();
                            long wait = next - System.currentTimeMillis();
                            if (wait > 0) {
                                Thread.sleep(wait);
                            }
                        }
                        sending.complete(null);
                    } catch (Throwable t) {
                        sending.completeExceptionally(t);
                    }
                });
                // 上报进行中、设备在线（轮换只发给在线设备，在线状态由 EMQX 上线事件经流水线写入）
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500))
                        .until(() -> acknowledged.get() >= 20);
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                        .untilAsserted(() -> assertThat(api.isDeviceOnline(creds.deviceKey())).isTrue());

                String rotationId = api.rotateCredential(creds.deviceKey());
                log.info("Scenario 12: rotation {} issued after {} acknowledged reports, killing transport 0",
                        rotationId, acknowledged.get());
                env.killTransport(0);

                sending.get(5, TimeUnit.MINUTES);
                await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() ->
                        assertThat(api.credentialRotations(creds.deviceKey()).path("items").get(0).path("state")
                                .asText()).as("state of rotation %s", rotationId).isEqualTo("COMPLETED"));
                // transport 被杀后下行条目可能重投，设备按 id 重发确认：只断言恰好一个不同的轮换 id
                assertThat(d.ackedRotationIds()).as("distinct rotations the device answered")
                        .containsExactly(rotationId);
                String newSecret = d.connectedSecret();
                assertThat(newSecret).as("the device is now connecting with the rotated secret")
                        .isNotEqualTo(oldSecret);

                // 旧密钥作废：用旧密钥连被拒；新密钥可连（上报已全部确认，连上顶掉设备自己的会话无妨）
                assertThatThrownBy(() -> probe(creds.deviceKey(), oldSecret).connect())
                        .isInstanceOfSatisfying(Mqtt5ConnAckException.class, e -> assertThat(
                                e.getMqttMessage().getReasonCode()).isIn(Mqtt5ConnAckReasonCode.NOT_AUTHORIZED,
                                Mqtt5ConnAckReasonCode.BAD_USER_NAME_OR_PASSWORD));
                Mqtt5BlockingClient withNew = probe(creds.deviceKey(), newSecret);
                withNew.connect();
                withNew.disconnect();

                await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.influxCount(productKey))
                                .as("points of scenario 12 in InfluxDB").isEqualTo(total));
                assertThat(env.deadLetters()).as("dead letters of scenario 12").doesNotContain(productKey);
                await().atMost(E2eEnvironment.CLAIM_MIN_IDLE.plusSeconds(60)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.pendingCount())
                                .as("pending entries in group conduit-server").isZero());
                assertThat(env.influxCount(productKey)).as("no extra points after the backlog drained")
                        .isEqualTo(total);

                env.startTransport(0);
                env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            } finally {
                if (sender != null) {
                    sender.interrupt();
                }
                if (device != null) {
                    device.close();
                }
                cleanUp(api, productKey);
            }
        }
    }

    /**
     * 场景 13：OTA 固件升级（V0.4-C）。上传随机 3 MiB 固件包，一台会处理升级协议的可靠上报设备（带 id，持续上报 120 条）在线，
     * 对它发起升级，设备收到通知后立即强杀 transport-0（设备此后的进度、重启后的 inform 都要经剩下的实例入库；
     * 下载走 server 的 HTTP 接口，不经 transport）。断言：升级 SUCCEEDED（重连后 inform 的版本等于目标）；设备下载内容的
     * SHA-256 等于包的值（也等于本地随机内容的哈希）；只收到这一个升级；期间上报计数守恒（InfluxDB 恰好 120 点、无死信、
     * 无待确认）。结束时恢复被杀的 transport。
     */
    @Test
    @Order(12)
    void scenario13OtaUpgradeSurvivesTransportKill() throws Exception {
        int total = 120;
        try (ConduitApiClient api = env.api()) {
            String productKey = api.findOrCreateProduct("e2e 场景 13 电表 "
                    + Long.toString(System.currentTimeMillis() % 1_000_000, 36), "standard-json");
            OtaE2eDevice device = null;
            Thread sender = null;
            try {
                byte[] firmware = new byte[3 * 1024 * 1024];
                new java.util.Random().nextBytes(firmware);
                String sha256 = dev.conduit.simulator.FirmwareDownloader.sha256Hex(firmware);
                com.fasterxml.jackson.databind.JsonNode pkg = api.uploadFirmware(productKey, "2.0.0",
                        "e2e-firmware-2.0.0.bin", firmware);
                assertThat(pkg.path("sha256").asText()).as("sha256 computed by the platform").isEqualTo(sha256);
                assertThat(pkg.path("size").asLong()).isEqualTo(firmware.length);

                DeviceCredentials creds = api.createDevice(productKey, "e2e 场景13 电表01");
                OtaE2eDevice d = new OtaE2eDevice(env.mqttHost(), env.mqttPort(), creds, "1.0.0");
                device = d;
                AtomicInteger acknowledged = new AtomicInteger();
                CompletableFuture<Void> sending = new CompletableFuture<>();
                sender = Thread.ofPlatform().name("e2e-scenario13-sender").daemon().start(() -> {
                    try {
                        String topic = "conduit/%s/%s/up/property".formatted(d.productKey(), d.deviceKey());
                        long lastTs = 0;
                        long next = System.currentTimeMillis();
                        for (int seq = 1; seq <= total; seq++) {
                            long ts = Math.max(System.currentTimeMillis(), lastTs + 1);
                            lastTs = ts;
                            String id = d.deviceKey() + "-" + seq;
                            Map<String, Object> params = new LinkedHashMap<>();
                            params.put("Ua", 220 + seq / 100.0);
                            d.publishUntilPlatformAcked(topic, id,
                                    dev.conduit.simulator.PayloadFormat.STANDARD.encode(id, ts, params), () -> false);
                            acknowledged.incrementAndGet();
                            next += INTERVAL.toMillis();
                            long wait = next - System.currentTimeMillis();
                            if (wait > 0) {
                                Thread.sleep(wait);
                            }
                        }
                        sending.complete(null);
                    } catch (Throwable t) {
                        sending.completeExceptionally(t);
                    }
                });
                // 上报进行中、设备在线（升级只发给在线设备），且 server 已记下设备上报的初始版本
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500))
                        .until(() -> acknowledged.get() >= 20);
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1))
                        .untilAsserted(() -> assertThat(api.isDeviceOnline(creds.deviceKey())).isTrue());

                String upgradeId = api.upgradeFirmware(creds.deviceKey(), pkg.path("id").asLong());
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100))
                        .until(() -> d.notificationsReceived() > 0);
                log.info("Scenario 13: upgrade {} notified after {} acknowledged reports, killing transport 0",
                        upgradeId, acknowledged.get());
                env.killTransport(0);

                sending.get(5, TimeUnit.MINUTES);
                await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() ->
                        assertThat(api.otaUpgrades(creds.deviceKey()).path("items").get(0).path("state").asText())
                                .as("state of upgrade %s", upgradeId).isEqualTo("SUCCEEDED"));
                com.fasterxml.jackson.databind.JsonNode upgrade = api.otaUpgrades(creds.deviceKey()).path("items")
                        .get(0);
                assertThat(upgrade.path("id").asText()).isEqualTo(upgradeId);
                assertThat(upgrade.path("targetVersion").asText()).isEqualTo("2.0.0");
                assertThat(d.upgradeIds()).as("distinct upgrades the device was notified of")
                        .containsExactly(upgradeId);
                assertThat(d.downloadedSha256()).as("SHA-256 of the firmware the device downloaded")
                        .isEqualTo(sha256);
                assertThat(d.currentVersion()).isEqualTo("2.0.0");

                await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.influxCount(productKey))
                                .as("points of scenario 13 in InfluxDB").isEqualTo(total));
                assertThat(env.deadLetters()).as("dead letters of scenario 13").doesNotContain(productKey);
                await().atMost(E2eEnvironment.CLAIM_MIN_IDLE.plusSeconds(60)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.pendingCount())
                                .as("pending entries in group conduit-server").isZero());
                assertThat(env.influxCount(productKey)).as("no extra points after the backlog drained")
                        .isEqualTo(total);

                env.startTransport(0);
                env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            } finally {
                if (sender != null) {
                    sender.interrupt();
                }
                if (device != null) {
                    device.close();
                }
                cleanUp(api, productKey);
            }
        }
    }

    /**
     * 场景 18：网关批量上报（V0.4-D spec 第 11 节）。新建网关产品（GATEWAY）与 1 台网关、一个直连产品的 20 台子设备并全部绑定；
     * 网关连设备监听器、login 20 台，等它们经网关在线后，每 {@link #INTERVAL} 发一批（带批次 id，每批 20 个条目、每台一个，
     * 条目 ts 在批内与跨批都严格递增），没等到 {@code down/sub/ack} 就原样重发。负载中先强杀 transport-a、等身份重新分完，
     * 再强杀持有子设备流较多的 server（按 BusSlots 算子设备所在的流、对照规则运行时的流持有者）并重启。
     * 断言：每台子设备在 InfluxDB 中恰为批数个点（按子设备 Key 守恒，重发按子设备 + ts 幂等覆盖不多出点）、死信中没有
     * 两个产品与网关、全部上行流无待确认；最后正常断开网关，20 台子设备都经级联变为离线。
     */
    @Test
    @Order(13)
    void gatewayBatchConservedAcrossKills() throws Exception {
        awaitRuntimeSettled(E2eEnvironment.SERVERS);
        String suffix = Long.toString(System.currentTimeMillis() % 1_000_000, 36);
        try (ConduitApiClient api = env.api()) {
            String childProduct = api.findOrCreateProduct("e2e 场景 18 子设备电表 " + suffix, "standard-json");
            String gatewayProduct = null;
            GatewayE2eDevice gateway = null;
            Thread sender = null;
            try {
                gatewayProduct = api.createProduct("e2e 场景 18 配电房网关 " + suffix, "standard-json", "GATEWAY");
                DeviceCredentials gw = api.createDevice(gatewayProduct, "e2e 场景18 网关01");
                List<String> childKeys = new ArrayList<>();
                for (int i = 1; i <= GATEWAY_CHILDREN; i++) {
                    childKeys.add(api.createDevice(childProduct, "e2e 场景18 电表%02d".formatted(i)).deviceKey());
                }
                assertThat(api.bindSubDevices(gw.deviceKey(), childKeys)).as("sub-devices bound")
                        .isEqualTo(GATEWAY_CHILDREN);

                GatewayE2eDevice g = new GatewayE2eDevice(env.mqttHost(), env.mqttPort(), gw, childKeys);
                gateway = g;
                g.connect();
                // login 经 transport → 总线 → 流水线写入在线状态（来源 gateway:{gwDk}）
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() ->
                        assertThat(childKeys.stream().filter(api::isDeviceOnline).count())
                                .as("children online via the gateway after login").isEqualTo(GATEWAY_CHILDREN));
                // 在线来源是网关（而不是被别的路径置为在线）
                assertThat(api.getDevice(childKeys.get(0)).path("onlineVia").asText(null))
                        .as("presence source of sub-device %s", childKeys.get(0))
                        .isEqualTo("gateway:" + gw.deviceKey());

                AtomicInteger acknowledged = new AtomicInteger();
                CompletableFuture<Void> sending = new CompletableFuture<>();
                sender = Thread.ofPlatform().name("e2e-scenario18-gateway").daemon().start(() -> {
                    try {
                        long lastTs = 0;
                        long next = System.currentTimeMillis();
                        for (int seq = 1; seq <= GATEWAY_BATCHES; seq++) {
                            List<Map<String, Object>> entries = new ArrayList<>();
                            // 本批第一个条目的 ts：不早于当前时间，且大于上一批最后一个条目；本批第 c 个条目取 lastTs + c，
                            // 发完后 lastTs 停在本批最后一个条目上。这样每台子设备每批一个不同的 ts，重发同一批时 ts 不变
                            lastTs = Math.max(System.currentTimeMillis(), lastTs + 1);
                            for (int c = 0; c < childKeys.size(); c++) {
                                long ts = lastTs + c;
                                Map<String, Object> entry = new LinkedHashMap<>();
                                entry.put("deviceKey", childKeys.get(c));
                                entry.put("ts", ts);
                                entry.put("params", Map.of("Ua", 220 + seq / 100.0));
                                entries.add(entry);
                            }
                            lastTs += childKeys.size() - 1;
                            g.publishBatchUntilAcked(g.deviceKey() + "-b" + seq, entries, () -> false);
                            acknowledged.incrementAndGet();
                            next += INTERVAL.toMillis();
                            long wait = next - System.currentTimeMillis();
                            if (wait > 0) {
                                Thread.sleep(wait);
                            }
                        }
                        sending.complete(null);
                    } catch (Throwable t) {
                        sending.completeExceptionally(t);
                    }
                });
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(200))
                        .until(() -> acknowledged.get() >= 20);

                int beforeTransportKill = acknowledged.get();
                assertThat(beforeTransportKill).as("batches acknowledged before the transport kill")
                        .isPositive().isLessThan(GATEWAY_BATCHES);
                log.info("Scenario 18: killing transport 0 after {} acknowledged batches", beforeTransportKill);
                env.killTransport(0);
                env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
                // 强杀 transport、身份重新分完之后仍有批次得到回执：负载跨过了这次故障
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(200))
                        .untilAsserted(() -> assertThat(acknowledged.get())
                                .as("batches acknowledged after the transport kill (before: %d)", beforeTransportKill)
                                .isGreaterThan(beforeTransportKill));
                log.info("Scenario 18: {} batches acknowledged after the transport kill", acknowledged.get());

                int victim = serverHoldingMostStreamsOf(childKeys);
                int beforeServerKill = acknowledged.get();
                assertThat(beforeServerKill).as("batches acknowledged before the server kill")
                        .isPositive().isLessThan(GATEWAY_BATCHES);
                log.info("Scenario 18: killing server-{} after {} acknowledged batches", victim, beforeServerKill);
                env.killServer(victim);
                // server 停着期间仍有批次得到回执（回执由 transport 写总线后发出，不经 server）：负载跨过了这次故障
                await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200))
                        .untilAsserted(() -> assertThat(acknowledged.get())
                                .as("batches acknowledged after the server kill (before: %d)", beforeServerKill)
                                .isGreaterThan(beforeServerKill));
                log.info("Scenario 18: {} batches acknowledged while server-{} was down", acknowledged.get(), victim);
                Thread.sleep(3_000);
                env.startServer();
                assertThat(sending.isDone()).as("the gateway must still be sending when both faults have been handled "
                        + "(%d of %d batches acknowledged)", acknowledged.get(), GATEWAY_BATCHES).isFalse();

                // 等待时间随批数增长：按节奏发完所需的 2 倍再加 2 分钟（覆盖重发与接手）
                sending.get(INTERVAL.toMillis() * GATEWAY_BATCHES * 2 + Duration.ofMinutes(2).toMillis(),
                        TimeUnit.MILLISECONDS);
                log.info("Scenario 18: all {} batches acknowledged; gateway retransmissions = {}, logins = {}",
                        GATEWAY_BATCHES, g.retransmissions(), g.logins());

                Map<String, Long> expected = new TreeMap<>();
                childKeys.forEach(k -> expected.put(k, (long) GATEWAY_BATCHES));
                await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.influxCountByDevice(childProduct))
                                .as("points per sub-device in InfluxDB").isEqualTo(expected));
                String dead = env.deadLetters();
                assertThat(dead).as("dead letters of scenario 18").doesNotContain(childProduct)
                        .doesNotContain(gatewayProduct).doesNotContain(gw.deviceKey());
                childKeys.forEach(k -> assertThat(dead).as("dead letters of sub-device %s", k).doesNotContain(k));
                await().atMost(E2eEnvironment.CLAIM_MIN_IDLE.plusSeconds(60)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.pendingCount())
                                .as("pending entries in group conduit-server").isZero());
                assertThat(env.influxCountByDevice(childProduct)).as("no extra points after the backlog drained")
                        .isEqualTo(expected);

                env.startTransport(0);
                env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
                // 正常断开网关：server 处理网关的 EMQX 断开事件时为全部子设备写下线（来源 gateway:{gwDk}）
                g.close();
                await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(1)).untilAsserted(() ->
                        assertThat(childKeys.stream().filter(api::isDeviceOnline).toList())
                                .as("children still online after the gateway disconnected").isEmpty());
                log.info("Scenario 18: every sub-device went offline after the gateway disconnected");
            } finally {
                if (sender != null) {
                    sender.interrupt();
                }
                if (gateway != null) {
                    gateway.close();
                }
                cleanUp(api, childProduct);
                if (gatewayProduct != null) {
                    cleanUp(api, gatewayProduct);
                }
            }
        }
    }

    /**
     * 持有给定子设备所在流最多的 server 序号：按 BusSlots 算出每台子设备在当前布局下的流号（去重），
     * 对照规则运行时状态中当前 epoch 各流的持有者计数，取最多者（相同时取先出现的）。
     */
    private int serverHoldingMostStreamsOf(List<String> deviceKeys) {
        JsonNode status = env.platformApi().status();
        long epoch = status.path("layout").path("epoch").asLong();
        int streams = status.path("layout").path("streams").asInt();
        Set<Integer> childStreams = new TreeSet<>();
        deviceKeys.forEach(k -> childStreams.add(dev.conduit.common.bus.BusSlots.streamOf(
                dev.conduit.common.bus.BusSlots.slotOf(k), streams)));
        Map<String, Integer> perOwner = new LinkedHashMap<>();
        for (JsonNode s : status.path("streams")) {
            if (s.path("epoch").asLong() == epoch && childStreams.contains(s.path("index").asInt())
                    && s.hasNonNull("owner")) {
                perOwner.merge(s.path("owner").asText(), 1, Integer::sum);
            }
        }
        String busiest = perOwner.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey)
                .orElseThrow(() -> new AssertionError("no live owner of the sub-device streams " + childStreams
                        + ": " + heldStreams(status)));
        int index = E2eEnvironment.serverIndexOf(busiest);
        assertThat(index).as("server of runtime instance %s", busiest).isNotNegative();
        log.info("Scenario 18: sub-device streams {} (S = {}) per owner {}", childStreams, streams, perOwner);
        return index;
    }

    /** 用给定密钥建一个连设备端口的探测客户端（clientId = 用户名 = deviceKey，鉴权要求两者一致；连上会顶掉同 clientId 的旧会话）。 */
    private Mqtt5BlockingClient probe(String deviceKey, String secret) {
        return MqttClient.builder().useMqttVersion5().identifier(deviceKey)
                .serverHost(env.mqttHost()).serverPort(env.mqttPort())
                .simpleAuth().username(deviceKey).password(secret.getBytes(StandardCharsets.UTF_8))
                .applySimpleAuth().buildBlocking();
    }

    /** 串行下发第 n 条指令并等到终态；断言 SUCCEEDED 并记录延迟。 */
    private static void issueAndAwait(ConduitApiClient api, String deviceKey, int n, List<String> ids,
                                      Map<String, Long> issuedAt, List<String> latencies) {
        String id = api.issueCommand(deviceKey, "ping", "{}");
        ids.add(id);
        issuedAt.put(id, System.nanoTime());
        recordLatency(n, id, awaitTerminal(api, deviceKey, id), issuedAt, latencies);
    }

    /** 记录第 n 条指令从下发到终态的耗时（毫秒）并断言其为 SUCCEEDED。 */
    private static void recordLatency(int n, String id, String status, Map<String, Long> issuedAt,
                                      List<String> latencies) {
        long ms = Duration.ofNanos(System.nanoTime() - issuedAt.get(id)).toMillis();
        latencies.add("#" + n + "=" + ms + "ms");
        log.info("Scenario 10: command #{} {} -> {} after {} ms", n, id, status, ms);
        assertThat(status).as("command #%d (%s)", n, id).isEqualTo("SUCCEEDED");
    }

    /** 轮询指令直到离开 PENDING / SENT（每 500 毫秒一次，最多 75 秒），返回此时的状态；超时则抛断言错误。 */
    private static String awaitTerminal(ConduitApiClient api, String deviceKey, String id) {
        long deadline = System.nanoTime() + Duration.ofSeconds(75).toNanos();
        String status;
        do {
            status = api.getCommand(deviceKey, id).path("status").asText();
            if (!"PENDING".equals(status) && !"SENT".equals(status)) {
                return status;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        } while (System.nanoTime() < deadline);
        throw new AssertionError("command " + id + " still " + status + " after 75s");
    }

    /**
     * 可靠上报场景：建产品「e2e 场景 N 电表」与 10 台带 id 的设备，确认 100 条平台回执后注入故障，
     * 等全部消息获得平台回执，再断言入库恰好、无死信、无待确认，最后等身份分配收敛；无论成败都清理本场景数据。
     */
    private void runReliableScenario(int n, Fault fault) throws Exception {
        try (ConduitApiClient api = env.api()) {
            ReliableDeviceFleet started = null;
            String productKey = api.findOrCreateProduct("e2e 场景 " + n + " 电表", "standard-json");
            try {
                List<DeviceCredentials> devices = new ArrayList<>();
                for (int i = 1; i <= DEVICES; i++) {
                    devices.add(api.createDevice(productKey, "e2e 场景%d 电表%02d".formatted(n, i)));
                }
                ReliableDeviceFleet fleet = new ReliableDeviceFleet(env.mqttHost(), env.mqttPort(), devices,
                        MESSAGES_PER_DEVICE, INTERVAL);
                started = fleet;
                CompletableFuture<Void> sending = fleet.start();
                fleet.awaitAcknowledged(100, Duration.ofSeconds(60));
                assertThat(sending.isDone()).as("the fault must land mid-stream").isFalse();
                log.info("Scenario {}: injecting the fault after {} platform acknowledgements", n,
                        fleet.acknowledged());

                fault.inject();
                sending.get(5, TimeUnit.MINUTES);
                log.info("Scenario {}: device-side retransmissions = {}", n, fleet.retransmissions());

                await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.influxCount(productKey)).isEqualTo(fleet.total()));
                assertThat(env.deadLetters()).doesNotContain(productKey);
                await().atMost(E2eEnvironment.CLAIM_MIN_IDLE.plusSeconds(60)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.pendingCount()).isZero());
                assertThat(env.influxCount(productKey)).isEqualTo(fleet.total());
                env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            } finally {
                if (started != null) {
                    started.stop();
                }
                cleanUp(api, productKey);
            }
        }
    }

    /** 默认负载（每台 {@value #MESSAGES_PER_DEVICE} 条）的场景，不要求负载持续到故障处理完毕，见下一个重载。 */
    private void runScenario(int n, Fault fault) throws Exception {
        runScenario(n, MESSAGES_PER_DEVICE, false, fault);
    }

    /**
     * 一个场景：建产品「e2e 场景 N 电表」与 10 台设备，开始发送，确认 100 条后注入故障，等发送结束，再做三项断言，
     * 最后等身份分配收敛；无论成败都删除本场景的设备与产品。
     *
     * @param messagesPerDevice    每台设备发送的条数
     * @param loadMustOutlastFault 为 true 时断言故障注入（含其中的等待，如等迁移完成）返回时设备仍在发送，
     *                             即整个过程都在负载之下；用于「负载下」扩容与调大 K 的场景
     */
    private void runScenario(int n, int messagesPerDevice, boolean loadMustOutlastFault, Fault fault)
            throws Exception {
        runScenario(n, messagesPerDevice, loadMustOutlastFault, fault, null);
    }

    /**
     * 同上，入库断言通过后再执行 verifier（可为 null），之后才等身份分配收敛与清理。
     */
    private void runScenario(int n, int messagesPerDevice, boolean loadMustOutlastFault, Fault fault,
                             Verifier verifier) throws Exception {
        try (ConduitApiClient api = env.api()) {
            DeviceFleet started = null;
            String productKey = api.findOrCreateProduct("e2e 场景 " + n + " 电表", "standard-json");
            try {
                List<DeviceCredentials> devices = new ArrayList<>();
                for (int i = 1; i <= DEVICES; i++) {
                    devices.add(api.createDevice(productKey, "e2e 场景%d 电表%02d".formatted(n, i)));
                }
                DeviceFleet fleet = new DeviceFleet(env.mqttHost(), env.mqttPort(), devices, messagesPerDevice,
                        INTERVAL);
                started = fleet;
                CompletableFuture<Void> sending = fleet.start();
                fleet.awaitAcked(100, Duration.ofSeconds(60));
                assertThat(sending.isDone()).as("the fault must land mid-stream").isFalse();
                log.info("Scenario {}: injecting the fault after {} acknowledged messages", n, fleet.acked());

                fault.inject();
                if (loadMustOutlastFault) {
                    assertThat(sending.isDone()).as("devices must still be sending when the fault has been handled "
                            + "(%d of %d acknowledged)", fleet.acked(), fleet.total()).isFalse();
                }
                // 等发送结束的上限 = 名义发送时长 + 5 分钟：负载很长时（场景 17 每台 1000 条 × 500 毫秒 = 500 秒），
                // 故障部分若很快结束，剩余的名义发送时间本身就可能超过固定的 5 分钟
                sending.get(INTERVAL.multipliedBy(messagesPerDevice).plusMinutes(5).toMillis(), TimeUnit.MILLISECONDS);
                log.info("Scenario {}: all {} messages acknowledged by EMQX", n, fleet.total());

                await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.influxCount(productKey))
                                .as("points of scenario %d in InfluxDB", n).isEqualTo(fleet.total()));
                assertThat(env.deadLetters()).as("dead letters of scenario %d", n).doesNotContain(productKey);
                await().atMost(E2eEnvironment.CLAIM_MIN_IDLE.plusSeconds(60)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.pendingCount())
                                .as("pending entries in group conduit-server").isZero());
                assertThat(env.influxCount(productKey)).as("no extra points after the backlog drained")
                        .isEqualTo(fleet.total());
                if (verifier != null) {
                    verifier.verify(devices.stream().map(DeviceCredentials::deviceKey).toList(), fleet.total());
                }
                env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
            } finally {
                if (started != null) {
                    started.stop();
                }
                cleanUp(api, productKey);
            }
        }
    }

    // ------------------------------------------------------------------ V0.5-A 规则运行时场景

    /**
     * 场景 14：负载下强杀持有规则流较多的 server（持有数相同时取状态列表中的第一个）。它的流在租约（30 秒）过期后由幸存者接手，
     * 从存档位置重放；断言：入库计数守恒；各设备自检去重测点数之和 = InfluxDB 点数；探针副作用每台恰为
     * floor(去重数 / 100) 行、键为 1..n（无重复、无遗漏）；最终当前 epoch 的全部流都由幸存者持有。
     * 接手后在负载下重启被杀的 server，流再次在两者之间分配。
     */
    @Test
    @Order(14)
    void killRuleStreamHolderKeepsCounts() throws Exception {
        awaitRuntimeSettled(E2eEnvironment.SERVERS);
        runScenario(14, RUNTIME_MESSAGES_PER_DEVICE, true, () -> {
            JsonNode status = env.platformApi().status();
            JsonNode busiest = null;
            for (JsonNode instance : status.path("instances")) {
                if (busiest == null || instance.path("heldStreams").asInt() > busiest.path("heldStreams").asInt()) {
                    busiest = instance;
                }
            }
            assertThat(busiest).as("a live rules runtime instance").isNotNull();
            String victim = busiest.path("instanceId").asText();
            int index = E2eEnvironment.serverIndexOf(victim);
            assertThat(index).as("server of runtime instance %s", victim).isNotNegative();
            log.info("Scenario 14: killing server-{} ({}), which holds {} stream(s); streams per instance: {}", index,
                    victim, busiest.path("heldStreams").asInt(), heldStreams(status));
            long killedAt = System.nanoTime();
            env.killServer(index);
            awaitRuntimeSettled(1);
            log.info("Scenario 14: the survivor holds every stream {} ms after the kill",
                    Duration.ofNanos(System.nanoTime() - killedAt).toMillis());
            assertThat(owners(env.platformApi().status())).as("owners of the current streams")
                    .doesNotContain(victim).hasSize(1);
            // 重启被杀的 server（负载仍在继续，流会再次在两者之间分配），使清理与后续场景照常连得上 server-0
            env.startServer();
        }, (keys, total) -> {
            assertRuntimeConservation(keys, total);
            assertThat(unownedCurrentStreams(env.platformApi().status())).as("unowned streams at the end").isEmpty();
        });
    }

    /**
     * 场景 15：负载下把流条数 S 从 16 扩到 32（平台接口，只接受当前 S 的 2 倍）。断言：2 分钟内旧 epoch 封口、
     * 32 条新流全部有持有者、16 条旧流全部交接（handed_over）；入库、自检计数与探针副作用三项守恒。
     * S 只增不减，本场景之后的场景按 32 条流判断（升级场景会重置布局）。
     */
    @Test
    @Order(15)
    void scaleStreams16To32UnderLoad() throws Exception {
        awaitRuntimeSettled(E2eEnvironment.SERVERS);
        JsonNode before = env.platformApi().status().path("layout");
        assertThat(before.path("streams").asInt()).as("streams before scaling").isEqualTo(16);
        long oldEpoch = before.path("epoch").asLong();
        runScenario(15, SCALE_MESSAGES_PER_DEVICE, true, () -> {
            long requestedAt = System.nanoTime();
            scaleTo(32);
            AtomicReference<String> problem = new AtomicReference<>();
            await().atMost(RUNTIME_TIMEOUT).pollInterval(Duration.ofSeconds(1)).untilAsserted(() -> {
                JsonNode st = env.platformApi().status();
                JsonNode layout = st.path("layout");
                assertThat(layout.path("epoch").asLong()).isEqualTo(oldEpoch + 1);
                assertThat(layout.path("streams").asInt()).isEqualTo(32);
                assertThat(layout.path("sealedAt").isNull() || layout.path("sealedAt").isMissingNode())
                        .as("epoch %d sealed", oldEpoch).isFalse();
                assertThat(unownedCurrentStreams(st)).as("current streams without a live owner").isEmpty();
                assertThat(env.psql("select count(*) from rule_stream_checkpoint where epoch = " + oldEpoch
                        + " and handed_over")).as("handed-over streams of epoch %d", oldEpoch).containsExactly("16");
            });
            log.info("Scenario 15: epoch {} sealed, 16 old streams handed over and 32 new streams held {} ms after "
                    + "the scale request", oldEpoch, Duration.ofNanos(System.nanoTime() - requestedAt).toMillis());
        }, (keys, total) -> {
            assertRuntimeConservation(keys, total);
            assertThat(unownedCurrentStreams(env.platformApi().status())).as("unowned streams at the end").isEmpty();
        });
    }

    // ------------------------------------------------------------------ V0.5-B 告警场景

    /** 场景 17 每轮越限与正常各发的条数。 */
    static final int ALARM_MESSAGES_PER_PHASE = 4;
    static final double ALARM_OVER = 95.0;
    static final double ALARM_NORMAL = 50.0;
    /** 新规则进入各实例规则缓存的等待：缓存每 5 秒（缺省 rule-poll）轮询一次，取两个周期加余量。 */
    static final Duration RULE_CACHE_WAIT = Duration.ofSeconds(12);
    /**
     * 场景 17 背景负载每台设备的条数：1000 × 500ms ≈ 500 秒。两次「换主 + 重启」各约 70～80 秒，每次最多再试
     * {@value #ALARM_KILL_ATTEMPTS} 轮，场景主体结束时负载须仍在发送。
     */
    static final int ALARM_LOAD_MESSAGES_PER_DEVICE = 1000;
    /** 每个强杀点最多尝试的轮数：强杀时存档已越过越限 / 恢复那条消息（重放覆盖不到）就换下一轮再试。 */
    static final int ALARM_KILL_ATTEMPTS = 3;

    /** 场景 17 强杀的时机：告警开启之后，或恢复之后。 */
    enum AlarmCrossing { OPEN, RECOVER }

    /**
     * 场景 17（V0.5-B spec 10）：负载下告警在换主时恰好一次。背景负载为另一产品 10 台设备（同场景 14 的守恒断言：入库、
     * 自检计数、探针副作用）。告警部分建「temp > 90，N = 0、M = 0」的阈值规则，一台设备逐轮交替上报越限值与正常值
     * （每轮 4 + 4 条，间隔 500 毫秒，ts 严格递增），N = 0 时每轮的第一条越限值即开、第一条正常值即恢复。
     * <p>两个强杀点：①某轮告警开启已写入数据库之后立即强杀持有该设备所在流的 server；②某轮告警恢复已写入之后同样强杀。
     * 强杀后读该流的存档位置 {@code resume_id}：它必须早于发送那条越限（正常）值之前读到的 Redis 时刻，
     * 即接手者必定从存档重放这次开启（恢复）——这样才验证了重放去重。存档已越过（每 5 秒一次）时换一轮重试，
     * 每个强杀点最多 {@value #ALARM_KILL_ATTEMPTS} 轮，都没落进窗口即失败。每次强杀后等幸存者接手全部流，再重启被杀的 server。
     * <p>断言：告警条数 = 轮数，按开启时刻排序后开启 / 恢复时刻与每轮第一条越限 / 正常值的 ts 逐一相等；每条告警的时间线
     * 恰为 OPENED、RECOVERED 各一条（没有「重复开启」备注），开启、恢复通知行各一条；该规则的 alarm_effect_key 恰为
     * 每轮的 OPENED / RECOVERED 键；再等两个存档周期后复查。
     */
    @Test
    @Order(16)
    void alarmExactlyOnceAcrossServerKill() throws Exception {
        awaitRuntimeSettled(E2eEnvironment.SERVERS);
        runScenario(17, ALARM_LOAD_MESSAGES_PER_DEVICE, true, this::alarmAcrossServerKills, (keys, total) -> {
            assertRuntimeConservation(keys, total);
            assertThat(unownedCurrentStreams(env.platformApi().status())).as("unowned streams at the end").isEmpty();
        });
    }

    /** 场景 17 的告警部分（在背景负载之下运行，见 {@link #alarmExactlyOnceAcrossServerKill}）；结束时删除所建规则、设备与产品。 */
    private void alarmAcrossServerKills() throws Exception {
        try (ConduitApiClient api = env.api()) {
            String productKey = api.findOrCreateProduct("e2e 场景 17 温控器 "
                    + Long.toString(System.currentTimeMillis() % 1_000_000, 36), "standard-json");
            Long ruleId = null;
            E2eDevice device = null;
            try {
                api.createProperty(productKey, "{\"identifier\":\"temp\",\"name\":\"温度\",\"dataType\":\"DOUBLE\","
                        + "\"unit\":\"℃\",\"decimals\":1}");
                ruleId = api.createAlarmRule(("{\"name\":\"e2e 场景17 温度越限\",\"type\":\"THRESHOLD\","
                        + "\"severity\":\"CRITICAL\",\"productKey\":\"%s\",\"params\":{\"property\":\"temp\","
                        + "\"op\":\"GT\",\"value\":90,\"durationMinutes\":0,\"recoverMinutes\":0}}")
                        .formatted(productKey));
                DeviceCredentials creds = api.createDevice(productKey, "e2e 场景17 温控器01");
                device = new E2eDevice(env.mqttHost(), env.mqttPort(), creds);
                AlarmSender sender = new AlarmSender(device);
                int stream = BusSlots.streamOf(BusSlots.slotOf(creds.deviceKey()),
                        env.platformApi().status().path("layout").path("streams").asInt());
                Thread.sleep(RULE_CACHE_WAIT.toMillis());

                // 基线与第 1 轮：确认规则已生效（第 1 轮的告警出现并恢复）
                sender.send(ALARM_NORMAL, 2);
                sender.episode();
                awaitAlarms(ruleId, 1, Duration.ofSeconds(60));

                killAfterCrossing(ruleId, stream, sender, AlarmCrossing.OPEN);
                killAfterCrossing(ruleId, stream, sender, AlarmCrossing.RECOVER);

                // 最后一轮：重启之后照常
                sender.episode();
                int episodes = sender.opens().size();
                awaitAlarms(ruleId, episodes, RUNTIME_TIMEOUT);
                assertAlarmsExactlyOnce(ruleId, creds.deviceKey(), sender);
                // 再等两个存档周期（5 秒）：换主重放不会在之后补出重复
                Thread.sleep(10_000);
                assertAlarmsExactlyOnce(ruleId, creds.deviceKey(), sender);
                log.info("Scenario 17: {} alarms opened and recovered exactly once across two server kills that "
                        + "forced a replay of the opening and of the recovery", episodes);
            } finally {
                if (device != null) {
                    device.close();
                }
                if (ruleId != null) {
                    try {
                        api.deleteAlarmRule(ruleId);
                    } catch (RuntimeException e) {
                        log.warn("Failed to delete e2e alarm rule {}", ruleId, e);
                    }
                }
                cleanUp(api, productKey);
            }
        }
    }

    /**
     * 发一轮（越限 4 条、正常 4 条），在 crossing 指定的那条（第一条越限 / 第一条正常值）的效果写入数据库后立即强杀
     * 持有该流的 server，再读该流的存档位置：早于发送那条之前读到的 Redis 时刻，说明接手者必定重放它，算一次有效强杀；
     * 否则（存档已越过）记一行日志、换一轮重试。每次强杀后都等幸存者接手全部流、重启被杀的 server、等收敛。
     *
     * @throws AssertionError {@value #ALARM_KILL_ATTEMPTS} 轮都没有落进窗口
     */
    private void killAfterCrossing(long ruleId, int stream, AlarmSender sender, AlarmCrossing crossing)
            throws Exception {
        for (int attempt = 1; attempt <= ALARM_KILL_ATTEMPTS; attempt++) {
            int victim = holderOf(stream);
            long before;
            long crossingTs;
            if (crossing == AlarmCrossing.OPEN) {
                before = redisMillis();
                sender.send(ALARM_OVER, 1);
                crossingTs = sender.opens().getLast();
                awaitAlarmEffect("opened_at", ruleId, crossingTs);
            } else {
                sender.send(ALARM_OVER, ALARM_MESSAGES_PER_PHASE);
                before = redisMillis();
                sender.send(ALARM_NORMAL, 1);
                crossingTs = sender.recoveries().getLast();
                awaitAlarmEffect("recovered_at", ruleId, crossingTs);
            }
            env.killServer(victim);
            String resumeId = checkpointOf(stream);
            long resumeMs = resumeId == null ? 0 : Long.parseLong(resumeId.substring(0, resumeId.indexOf('-')));
            boolean replays = resumeMs < before;
            log.info("Scenario 17: {} attempt {}: killed server-{} (holder of stream {}) after the {} at ts {} was "
                    + "written; checkpoint resume_id {} vs Redis time {} before the message -> {}", crossing, attempt,
                    victim, stream, crossing, crossingTs, resumeId, before,
                    replays ? "the survivor must replay it" : "checkpoint already past it, retrying");
            // 本轮剩下的消息
            if (crossing == AlarmCrossing.OPEN) {
                sender.send(ALARM_OVER, ALARM_MESSAGES_PER_PHASE - 1);
                sender.send(ALARM_NORMAL, ALARM_MESSAGES_PER_PHASE);
            } else {
                sender.send(ALARM_NORMAL, ALARM_MESSAGES_PER_PHASE - 1);
            }
            awaitRuntimeSettled(1);
            env.startServer();
            awaitRuntimeSettled(E2eEnvironment.SERVERS);
            if (replays) {
                return;
            }
        }
        throw new AssertionError("Scenario 17: no " + crossing + " kill landed before the stream checkpoint in "
                + ALARM_KILL_ATTEMPTS + " attempts, so the replay path was not exercised");
    }

    /** 等到该规则开启（opened_at）或恢复（recovered_at）时刻为 ts 的告警出现在数据库中（每 50 毫秒发起一次查询，psql 本身约需几十毫秒）。 */
    private void awaitAlarmEffect(String column, long ruleId, long ts) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50)).until(() -> !env.psql(
                "select 1 from alarm where rule_id = " + ruleId + " and (extract(epoch from " + column
                        + ") * 1000)::bigint = " + ts).isEmpty());
    }

    /** 当前 epoch 第 stream 条流的存档位置 resume_id；还没有存档时为 null。 */
    private String checkpointOf(int stream) throws Exception {
        long epoch = env.platformApi().status().path("layout").path("epoch").asLong();
        List<String> rows = env.psql("select resume_id from rule_stream_checkpoint where epoch = " + epoch
                + " and stream_index = " + stream);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Redis 服务端当前时刻（毫秒）：条目 id 取同一时钟，此刻之后写入的条目 id 的毫秒不小于它。 */
    private long redisMillis() throws Exception {
        List<String> lines = env.redisCli("TIME").lines().map(String::trim).filter(l -> !l.isEmpty()).toList();
        return Long.parseLong(lines.get(0)) * 1000 + Long.parseLong(lines.get(1)) / 1000;
    }

    /**
     * 场景 17 的设备：按 500 毫秒间隔逐条上报 temp（ts 严格递增），每条等到 PUBACK；记下每轮第一条越限值与第一条正常值的 ts。
     */
    private static final class AlarmSender {
        private final E2eDevice device;
        private final String topic;
        private final List<Long> opens = new ArrayList<>();
        private final List<Long> recoveries = new ArrayList<>();
        private long lastTs;
        private int seq;
        private boolean over;

        AlarmSender(E2eDevice device) {
            this.device = device;
            this.topic = "conduit/%s/%s/up/property".formatted(device.productKey(), device.deviceKey());
        }

        /** 发一整轮：越限值与正常值各 ALARM_MESSAGES_PER_PHASE（4）条。 */
        void episode() throws InterruptedException {
            send(ALARM_OVER, ALARM_MESSAGES_PER_PHASE);
            send(ALARM_NORMAL, ALARM_MESSAGES_PER_PHASE);
        }

        /** 连发 n 条取值为 value 的上报；从正常转为越限（或反之）的那一条记为开启（恢复）时刻。 */
        void send(double value, int n) throws InterruptedException {
            for (int i = 0; i < n; i++) {
                long ts = Math.max(System.currentTimeMillis(), lastTs + 1);
                lastTs = ts;
                boolean isOver = value > 90;
                if (isOver && !over) {
                    opens.add(ts);
                } else if (!isOver && over) {
                    recoveries.add(ts);
                }
                over = isOver;
                seq++;
                device.publishUntilAcked(topic, PayloadFormat.STANDARD.encode(device.deviceKey() + "-" + seq, ts,
                        Map.of("temp", value)), () -> false);
                Thread.sleep(INTERVAL.toMillis());
            }
        }

        List<Long> opens() {
            return opens;
        }

        List<Long> recoveries() {
            return recoveries;
        }
    }

    /** 当前持有第 stream 条流（当前 epoch）的 server 下标。 */
    private int holderOf(int stream) {
        JsonNode status = env.platformApi().status();
        long epoch = status.path("layout").path("epoch").asLong();
        for (JsonNode s : status.path("streams")) {
            if (s.path("epoch").asLong() == epoch && s.path("index").asInt() == stream) {
                int index = E2eEnvironment.serverIndexOf(s.path("owner").asText(""));
                assertThat(index).as("server holding stream %d: %s", stream, s).isNotNegative();
                return index;
            }
        }
        throw new AssertionError("stream " + stream + " of epoch " + epoch + " not in the status: " + status);
    }

    /** 等到该规则恰有 count 条告警且全部已恢复。 */
    private void awaitAlarms(long ruleId, int count, Duration timeout) {
        await().atMost(timeout).pollInterval(Duration.ofSeconds(2)).untilAsserted(() -> assertThat(env.psql(
                "select count(*) || '|' || count(*) filter (where status = 'RECOVERED') from alarm where rule_id = "
                        + ruleId)).as("alarms of rule %d (total|recovered)", ruleId)
                .containsExactly(count + "|" + count));
    }

    /**
     * 恰好一次：告警按开启时刻排序后与设备记下的每轮开启 / 恢复 ts 一一对应；每条告警的时间线恰为 OPENED、RECOVERED
     * 各一条（总数 2，没有「重复开启已忽略」之类的备注），OPENED / RECOVERED 通知行各恰好一条；该规则的副作用键恰为每轮的
     * OPENED 与 RECOVERED 键。
     */
    private void assertAlarmsExactlyOnce(long ruleId, String deviceKey, AlarmSender sender) throws Exception {
        List<String> expectedAlarms = new ArrayList<>();
        Set<String> expectedKeys = new TreeSet<>();
        assertThat(sender.recoveries()).as("recoveries sent").hasSameSizeAs(sender.opens());
        for (int i = 0; i < sender.opens().size(); i++) {
            long open = sender.opens().get(i);
            long recover = sender.recoveries().get(i);
            expectedAlarms.add(open + "|" + recover + "|RECOVERED|1|1|2|1|1");
            expectedKeys.add("alarm:" + ruleId + ":" + deviceKey + ":OPENED:" + open);
            expectedKeys.add("alarm:" + ruleId + ":" + deviceKey + ":RECOVERED:" + recover);
        }
        List<String> alarms = env.psql("""
                select (extract(epoch from a.opened_at) * 1000)::bigint || '|'
                       || (extract(epoch from a.recovered_at) * 1000)::bigint || '|' || a.status || '|'
                       || (select count(*) from alarm_event e where e.alarm_id = a.id and e.kind = 'OPENED') || '|'
                       || (select count(*) from alarm_event e where e.alarm_id = a.id and e.kind = 'RECOVERED') || '|'
                       || (select count(*) from alarm_event e where e.alarm_id = a.id) || '|'
                       || (select count(*) from alarm_notification n where n.alarm_id = a.id and n.event = 'OPENED') || '|'
                       || (select count(*) from alarm_notification n where n.alarm_id = a.id and n.event = 'RECOVERED')
                from alarm a where a.rule_id = %d order by a.opened_at, a.id
                """.formatted(ruleId));
        assertThat(alarms).as("alarms of rule %d: opened|recovered|status|OPENED events|RECOVERED events|"
                + "all events|OPENED notifications|RECOVERED notifications", ruleId)
                .containsExactlyElementsOf(expectedAlarms);
        List<String> keys = env.psql("select effect_key from alarm_effect_key where effect_key like 'alarm:"
                + ruleId + ":%' order by effect_key");
        assertThat(keys).as("effect keys of rule %d", ruleId).doesNotHaveDuplicates()
                .containsExactlyInAnyOrderElementsOf(expectedKeys);
    }

    /**
     * 场景 16：从旧单流升级（spec 第 9 节）。停掉全部进程、删除布局键与全部上行流、清空运行时表，模拟升级前的环境；
     * server-0 以「旧版」方式启动（关闭布局服务与规则运行时，只读旧单流），transport 无布局时写旧单流；
     * 设备 A 组（每台 450 条）开始上报、确认已写进旧单流后，按「先 server、后 transport」升级：两个 server 以新版启动
     * （初始化布局 epoch 1、prevEpoch 0），再逐个正常重启 transport；等旧单流封口。断言 A 组全部入库且只入一次。
     * 封口之后另一组设备 B（每台 250 条）上报，断言入库、自检计数、探针副作用三项守恒（规则运行时不处理旧单流，
     * 封口前的数据不在计数口径内），最终 16 条流都有持有者。
     * <p>封口的判据另行核对（spec 3.3）：封口时全部存活 transport 都在 {@code switched:1} 集合里，
     * {@code sealedAt − switchedAt ≥ seal-grace}（e2e 用缺省 30 秒），且封口之后旧单流没有写入（最后条目 id 的毫秒 ≤ 封口时刻）。
     * 成员与已切换集合取自后台采样器第一次看到封口的那次原子采样（每 300 毫秒一次，从 server 升级前开始）。
     * <p>局限：transport 没有「不读布局」的开关，每 2 秒检查时就会读到 server 初始化的布局并切过去，
     * 所以本场景中新旧 transport 共存只有约 2 秒，之后的逐个重启只验证重启期间写入正常。
     * 旧单流（epoch 0）数据的「只入一次」指：全部入库、没有多出的点、无待确认、无死信
     * （InfluxDB 按设备 + ts 幂等，重复写入不会多出点，这一断言不区分「写了一次」与「重复写入被覆盖」）。
     */
    @Test
    // 必须是最后一个场景：会删除布局键与全部上行流、清空规则运行时表（resetBusToLegacy）
    @Order(17)
    void upgradeFromLegacyStream() throws Exception {
        env.killServers();
        env.killTransports();
        env.resetBusToLegacy();
        // 旧版 server：不初始化布局（只读旧单流）、没有规则运行时
        env.startServer(0, Map.of("CONDUIT_BUS_LAYOUT_ENABLED", "false", "CONDUIT_RULES_RUNTIME_ENABLED", "false"));
        env.startTransports();
        env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
        assertThat(env.redisCli("EXISTS", "conduit:bus:layout")).as("no bus layout before the upgrade").isEqualTo("0");

        // 450 × 500ms ≈ 225 秒：覆盖 server 升级、逐个重启 3 个 transport（约 2 分钟）直到封口，混跑期间一直有负载
        int perDevice = 450;
        try (ConduitApiClient api = env.api()) {
            DeviceFleet started = null;
            String productKey = api.findOrCreateProduct("e2e 场景 16 旧流电表", "standard-json");
            try {
                List<DeviceCredentials> devices = new ArrayList<>();
                for (int i = 1; i <= DEVICES; i++) {
                    devices.add(api.createDevice(productKey, "e2e 场景16 旧流电表%02d".formatted(i)));
                }
                DeviceFleet fleet = new DeviceFleet(env.mqttHost(), env.mqttPort(), devices, perDevice, INTERVAL);
                started = fleet;
                CompletableFuture<Void> sending = fleet.start();
                fleet.awaitAcked(100, Duration.ofSeconds(60));
                assertThat(Long.parseLong(env.redisCli("XLEN", "conduit:stream:up")))
                        .as("entries written to the legacy stream").isPositive();
                assertThat(env.upStreamKeys()).as("up streams before the upgrade").containsExactly("conduit:stream:up");
                log.info("Scenario 16: {} messages acknowledged on the legacy stream, upgrading the servers",
                        fleet.acked());

                // 封口采样器：从 server 升级前开始，每 300 毫秒原子读一次「封口键 / 存活 transport / switched:1」，
                // 记下第一次看到封口的那一份——封口判据要对照封口时刻的成员，而不是重启之后的成员
                AtomicReference<E2eEnvironment.SealSample> firstSealed = new AtomicReference<>();
                AtomicReference<Throwable> samplerError = new AtomicReference<>();
                Thread sampler = Thread.ofPlatform().name("e2e-seal-sampler").daemon().start(() -> {
                    try {
                        while (firstSealed.get() == null && !Thread.currentThread().isInterrupted()) {
                            E2eEnvironment.SealSample s = env.sampleSeal(0, 1);
                            if (s.sealedAt() != null) {
                                firstSealed.set(s);
                                return;
                            }
                            Thread.sleep(300);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Throwable t) {
                        samplerError.set(t);
                    }
                });

                env.killServer(0);
                env.startServer();
                JsonNode layout = env.platformApi().status().path("layout");
                assertThat(layout.path("epoch").asLong()).as("epoch after the server upgrade").isEqualTo(1);
                assertThat(layout.path("prevEpoch").asLong()).as("previous epoch = the legacy stream").isZero();
                for (int i = 0; i < E2eEnvironment.TRANSPORT_NAMES.size(); i++) {
                    log.info("Scenario 16: restarting {} ({} acknowledged)", E2eEnvironment.TRANSPORT_NAMES.get(i),
                            fleet.acked());
                    env.stopTransport(i);
                    env.startTransport(i);
                    env.awaitAllIdentitiesHeld(REBALANCE_TIMEOUT);
                }
                assertThat(sending.isDone()).as("devices must still be sending after the rolling restart "
                        + "(%d of %d acknowledged)", fleet.acked(), fleet.total()).isFalse();
                E2eEnvironment.SealSample seal;
                try {
                    await().atMost(RUNTIME_TIMEOUT).pollInterval(Duration.ofMillis(300)).until(() -> {
                        if (samplerError.get() != null) {
                            throw new IllegalStateException("seal sampler failed", samplerError.get());
                        }
                        return firstSealed.get() != null;
                    });
                    seal = firstSealed.get();
                } finally {
                    sampler.interrupt();
                }
                // 封口判据（spec 3.3）：封口那一刻的每个存活 transport 都已在 switched:1 中，且距切换已过 seal-grace
                assertThat(seal.live()).as("live transport members when the seal became visible").isNotEmpty();
                assertThat(seal.switched()).as("switched:1 when the seal became visible (live = %s)", seal.live())
                        .containsAll(seal.live());
                long sealedAt = seal.sealedAt();
                long switchedAt = env.platformApi().status().path("layout").path("switchedAt").asLong();
                assertThat(sealedAt - switchedAt).as("sealedAt - switchedAt (ms)")
                        .isGreaterThanOrEqualTo(SEAL_GRACE.toMillis());
                log.info("Scenario 16: the legacy stream is sealed {} ms after the switch; at the seal live={} "
                        + "switched={} ({} of {} acknowledged)", sealedAt - switchedAt, seal.live(), seal.switched(),
                        fleet.acked(), fleet.total());

                sending.get(5, TimeUnit.MINUTES);
                await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.influxCount(productKey))
                                .as("points of the legacy-phase fleet").isEqualTo(fleet.total()));
                assertThat(env.deadLetters()).as("dead letters of the legacy-phase fleet").doesNotContain(productKey);
                await().atMost(E2eEnvironment.CLAIM_MIN_IDLE.plusSeconds(60)).pollInterval(Duration.ofSeconds(3))
                        .untilAsserted(() -> assertThat(env.pendingCount())
                                .as("pending entries in group conduit-server").isZero());
                assertThat(env.influxCount(productKey)).as("every entry ingested exactly once")
                        .isEqualTo(fleet.total());
                // 封口之后旧单流没有任何写入：最后生成的条目 id 的毫秒（Redis 时钟）不晚于封口时刻（同为 Redis 时钟）
                assertThat(env.lastGeneratedMillis("conduit:stream:up"))
                        .as("last entry id (ms) of the legacy stream vs sealedAt %d", sealedAt)
                        .isLessThanOrEqualTo(sealedAt);
                log.info("Scenario 16: legacy stream holds {} entries after the drain",
                        env.redisCli("XLEN", "conduit:stream:up"));
            } finally {
                if (started != null) {
                    started.stop();
                }
                cleanUp(api, productKey);
            }
        }

        awaitRuntimeSettled(E2eEnvironment.SERVERS);
        runScenario(16, RUNTIME_MESSAGES_PER_DEVICE, false, () -> {
        }, (keys, total) -> {
            assertRuntimeConservation(keys, total);
            JsonNode st = env.platformApi().status();
            assertThat(st.path("layout").path("streams").asInt()).isEqualTo(16);
            assertThat(unownedCurrentStreams(st)).as("unowned streams at the end").isEmpty();
        });
    }

    /**
     * 自检计数与探针副作用守恒：等到各设备去重测点数之和等于 total（计数取自存档，最多落后一个存档间隔），
     * 再等每台设备的探针副作用恰为 probe:设备:1..floor(去重数 / 100)。
     */
    private void assertRuntimeConservation(List<String> deviceKeys, long total) {
        Map<String, Long> dedup = new TreeMap<>();
        await().atMost(RUNTIME_TIMEOUT).pollInterval(Duration.ofSeconds(2)).untilAsserted(() -> {
            PlatformApi platform = env.platformApi();
            dedup.clear();
            for (String key : deviceKeys) {
                dedup.put(key, platform.counter(key).map(c -> c.path("dedupProperties").asLong()).orElse(0L));
            }
            assertThat(dedup.values().stream().mapToLong(Long::longValue).sum())
                    .as("sum of self-check dedup counts %s", dedup).isEqualTo(total);
        });
        Map<String, Set<String>> expected = new TreeMap<>();
        dedup.forEach((key, count) -> {
            Set<String> effects = new TreeSet<>();
            for (long n = 1; n <= count / PROBE_STEP; n++) {
                effects.add("probe:" + key + ":" + n);
            }
            expected.put(key, effects);
        });
        String in = String.join(",", deviceKeys.stream().map(k -> "'" + k.replace("'", "''") + "'").toList());
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofSeconds(2)).untilAsserted(() -> {
            Map<String, Set<String>> actual = new TreeMap<>();
            deviceKeys.forEach(k -> actual.put(k, new TreeSet<>()));
            List<String> rows = env.psql("select device_key || '|' || effect_key from rule_runtime_probe_effect "
                    + "where device_key in (" + in + ")");
            for (String row : rows) {
                int bar = row.indexOf('|');
                actual.get(row.substring(0, bar)).add(row.substring(bar + 1));
            }
            assertThat(actual).as("probe side effects per device").isEqualTo(expected);
        });
        log.info("Self-check counts match ingestion ({} points); probe effects per device: {}", total,
                expected.values().stream().map(Set::size).toList());
    }

    /**
     * 等规则运行时收敛：恰有 instances 个存活实例，当前 epoch 的每条流都由其中之一持有，且（实例数不超过流数时）每个实例都持有流。
     */
    private void awaitRuntimeSettled(int instances) {
        AtomicReference<String> last = new AtomicReference<>();
        try {
            await().atMost(RUNTIME_TIMEOUT).pollInterval(Duration.ofSeconds(1)).until(() -> {
                JsonNode st = env.platformApi().status();
                last.set(heldStreams(st) + ", unowned " + unownedCurrentStreams(st));
                Set<String> live = new HashSet<>();
                st.path("instances").forEach(i -> live.add(i.path("instanceId").asText()));
                Set<String> owning = owners(st);
                return live.size() == instances && unownedCurrentStreams(st).isEmpty()
                        && owning.equals(live);
            });
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError("Rules runtime did not settle on " + instances + " instance(s) within "
                    + RUNTIME_TIMEOUT + ": " + last.get(), e);
        }
        log.info("Rules runtime settled: {}", last.get());
    }

    /** 当前 epoch 中没有存活持有者的流号（持有者不在存活实例列表里也算没有）。 */
    private static List<Integer> unownedCurrentStreams(JsonNode status) {
        long epoch = status.path("layout").path("epoch").asLong();
        Set<String> live = new HashSet<>();
        status.path("instances").forEach(i -> live.add(i.path("instanceId").asText()));
        List<Integer> out = new ArrayList<>();
        int seen = 0;
        for (JsonNode s : status.path("streams")) {
            if (s.path("epoch").asLong() != epoch) {
                continue;
            }
            seen++;
            if (!live.contains(s.path("owner").asText(""))) {
                out.add(s.path("index").asInt());
            }
        }
        if (seen != status.path("layout").path("streams").asInt()) {
            out.add(-1);
        }
        return out;
    }

    /** 当前 epoch 各流的持有者集合（不含空）。 */
    private static Set<String> owners(JsonNode status) {
        long epoch = status.path("layout").path("epoch").asLong();
        Set<String> out = new TreeSet<>();
        for (JsonNode s : status.path("streams")) {
            if (s.path("epoch").asLong() == epoch && s.hasNonNull("owner")) {
                out.add(s.path("owner").asText());
            }
        }
        return out;
    }

    /** 各存活实例持有的流数（含未交接的旧流），用于日志。 */
    private static Map<String, Integer> heldStreams(JsonNode status) {
        Map<String, Integer> out = new TreeMap<>();
        status.path("instances").forEach(i -> out.put(i.path("instanceId").asText(), i.path("heldStreams").asInt()));
        return out;
    }

    /** 请求扩容到 streams 条；409 RUNTIME_NOT_READY（流刚换手、暂无持有者）时每 2 秒重试，最多 60 秒。 */
    private void scaleTo(int streams) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (true) {
            PlatformApi.Response r = env.platformApi().scale(streams);
            if (r.status() == 200) {
                log.info("Bus layout scaled to {} streams: {}", streams, r.body());
                return;
            }
            boolean retry = r.status() == 409 && "RUNTIME_NOT_READY".equals(r.body().path("code").asText());
            if (!retry || System.nanoTime() > deadline) {
                throw new AssertionError("scaling to " + streams + " streams returned " + r.status() + ": " + r.body());
            }
            log.info("Scaling deferred: {}", r.body());
            Thread.sleep(2_000);
        }
    }

    /** 删除本场景的设备与产品（产品下还有设备时服务端返回 409，所以先删设备）；失败只记 WARN，不掩盖测试结果。 */
    private static void cleanUp(ConduitApiClient api, String productKey) {
        try {
            for (String deviceKey : api.listDeviceKeys(productKey)) {
                api.deleteDevice(deviceKey);
            }
            api.deleteProduct(productKey);
        } catch (RuntimeException e) {
            log.warn("Failed to clean up e2e product {}", productKey, e);
        }
    }
}
