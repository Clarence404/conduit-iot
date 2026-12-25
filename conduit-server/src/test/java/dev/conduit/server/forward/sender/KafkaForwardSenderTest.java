package dev.conduit.server.forward.sender;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.forward.DataForward;
import dev.conduit.server.forward.sender.ForwardSender.Batch;
import dev.conduit.server.forward.sender.ForwardSender.Credentials;
import dev.conduit.server.webhook.WebhookHttpClient;
import dev.conduit.server.webhook.WebhookHttpClient.Result;
import org.apache.kafka.clients.producer.LoginLimitsAccess;
import org.apache.kafka.common.network.TransportLayer;
import org.apache.kafka.common.protocol.Errors;
import org.apache.kafka.common.security.JaasContext;
import org.apache.kafka.common.config.types.Password;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Kafka 转发，对着假服务器。升级 kafka-clients 后本测试必须通过：地址检查用到了客户端内部接口（见 GuardedKafkaProducer）。
 */
class KafkaForwardSenderTest {

    private static final Credentials NONE = new Credentials(null, null, null, null);
    private static final Batch BATCH = new Batch("b-1", "telemetry", "huadong",
            List.of("{\"deviceKey\":\"d1\",\"values\":{\"p\":1.0E7}}", "{\"deviceKey\":\"d2\",\"values\":{\"p\":2}}"));

    private final WebhookHttpClient network = mock(WebhookHttpClient.class);
    private final KafkaForwardSender sender = new KafkaForwardSender(network, new ObjectMapper(), 2000);
    private FakeKafka kafka;

    @BeforeEach
    void setUp() throws Exception {
        kafka = new FakeKafka();
        when(network.resolvePermitted(eq("localhost"), anyBoolean())).thenReturn(new InetAddress[]{InetAddress.getByName("localhost")});
        when(network.resolvePermitted(eq("127.0.0.1"), anyBoolean())).thenThrow(blocked());
        when(network.resolvePermitted(eq("internal.test"), anyBoolean())).thenThrow(blocked());
    }

    private static Exception blocked() throws Exception {
        var c = WebhookHttpClient.BlockedAddressException.class.getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    @AfterEach
    void tearDown() throws Exception {
        sender.shutdown();
        kafka.close();
    }

    private DataForward forward() {
        DataForward f = new DataForward();
        f.setId(7L);
        f.setVersion(1);
        f.setServers("localhost:" + kafka.port());
        f.setTopic("iot-data");
        f.setTls(false);
        return f;
    }

    /** 每条一条消息：键为设备 Key，正文逐字节不变，消息头带批次与租户；连接复用。 */
    @Test
    void deliversOneMessagePerRecord() {
        Result r = sender.send(forward(), NONE, BATCH);
        assertThat(r.error()).isNull();
        assertThat(kafka.messages).extracting(FakeKafka.Message::key).containsExactly("d1", "d2");
        assertThat(kafka.messages).extracting(FakeKafka.Message::value).containsExactlyElementsOf(BATCH.records());
        assertThat(kafka.messages.getFirst().headers()).isEqualTo(Map.of("id", "b-1", "event", "telemetry", "tenant", "huadong"));
        int connections = kafka.connections.get();
        assertThat(sender.send(forward(), NONE, BATCH).ok()).isTrue();
        assertThat(kafka.connections).hasValue(connections);
    }

    /** 对方告知的服务器地址（字面 IP 与域名）不允许时，一次都不连接。 */
    @Test
    void neverConnectsToForbiddenAdvertisedAddress() throws Exception {
        try (FakeKafka victim = new FakeKafka()) {
            for (String host : List.of("127.0.0.1", "internal.test")) {
                kafka.advertisedHost = host;
                kafka.advertisedPort = victim.port();
                Result r = sender.send(forward(), NONE, BATCH);
                assertThat(r.error()).as(host).isEqualTo(WebhookHttpClient.BLOCKED_ADDRESS);
            }
            assertThat(victim.connections).hasValue(0);
            assertThat(kafka.messages).isEmpty();
        }
    }

    /**
     * 对方不是 Kafka（误填成网站）或恶意给出超大长度：很快失败，不按那个长度分配内存（{@code HTTP} 会被当成 1.2 GB，
     * 生产环境内存耗尽即整个进程退出）。登录前与登录后的读取路径不同，两种都测。
     */
    @Test
    void hugeResponseLengthIsRejected() throws Exception {
        for (boolean login : new boolean[]{false, true}) {
            try (ServerSocket web = new ServerSocket(0, 50, InetAddress.getByName("localhost"))) {
                reply(web, in -> "HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                DataForward f = forward();
                f.setVersion(login ? 3 : 2);
                f.setServers("localhost:" + web.getLocalPort());
                if (login) {
                    f.setUsername("u");
                    f.setMechanism("PLAIN");
                }
                com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
                long before = threads.getTotalThreadAllocatedBytes();
                Result r = sender.send(f, NONE, BATCH);
                assertThat(r.ok()).isFalse();
                assertThat(threads.getTotalThreadAllocatedBytes() - before).as("login=" + login).isLessThan(200L << 20);
            }
        }
    }

    /** SCRAM 的迭代次数由对方给：离谱的直接拒绝，不会占着一个核算上几十分钟。 */
    @Test
    void absurdScramIterationsAreRejected() throws Exception {
        TransportLayer inner = mock(TransportLayer.class);
        for (String count : List.of("4096", "600000", "2147483647", "99999999999")) {
            byte[] text = ("r=abc,s=c2FsdA==,i=" + count).getBytes(StandardCharsets.UTF_8);
            ByteBuffer frame = ByteBuffer.allocate(4 + text.length).putInt(text.length).put(text).flip();
            when(inner.read(any(ByteBuffer.class))).thenAnswer(x -> {
                ByteBuffer dst = x.getArgument(0);
                int n = Math.min(dst.remaining(), frame.remaining());
                for (int i = 0; i < n; i++) {
                    dst.put(frame.get());
                }
                return n;
            });
            TransportLayer limited = LoginLimitsAccess.limit(inner, 1024);
            limited.read(ByteBuffer.allocate(4));
            ByteBuffer body = ByteBuffer.allocate(text.length);
            if (count.length() <= 6) {
                assertThat(limited.read(body)).isEqualTo(text.length);
            } else {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> limited.read(body))
                        .isInstanceOf(org.apache.kafka.common.errors.SaslAuthenticationException.class);
            }
        }
    }

    /** 每来一个连接，读到数据后回一段固定内容。 */
    private static void reply(ServerSocket server, java.util.function.Function<byte[], byte[]> answer) {
        Thread.ofPlatform().daemon().start(() -> {
            while (!server.isClosed()) {
                try (java.net.Socket s = server.accept()) {
                    byte[] in = new byte[1024];
                    int n = s.getInputStream().read(in);
                    s.getOutputStream().write(answer.apply(java.util.Arrays.copyOf(in, Math.max(n, 0))));
                    s.getOutputStream().flush();
                    Thread.sleep(200);
                } catch (java.io.IOException | InterruptedException e) {
                    // 下一个连接
                }
            }
        });
    }

    /** 填的地址本身不允许时，当场失败。 */
    @Test
    void blockedBootstrapFailsAtOnce() {
        DataForward f = forward();
        f.setServers("internal.test:" + kafka.port());
        assertThat(sender.send(f, NONE, BATCH).error()).isEqualTo(WebhookHttpClient.BLOCKED_ADDRESS);
        assertThat(kafka.connections).hasValue(0);
    }

    @Test
    void reportsMissingTopicAndRejection() {
        kafka.topicExists = false;
        Result missing = sender.send(forward(), NONE, BATCH);
        assertThat(missing.error()).isEqualTo(ForwardSender.TOPIC_NOT_FOUND);
        assertThat(missing.durationMs()).isLessThan(20_000);
        kafka.topicExists = true;
        kafka.produceError = Errors.TOPIC_AUTHORIZATION_FAILED;
        assertThat(sender.send(forward(), NONE, BATCH).error()).isEqualTo(ForwardSender.REJECTED);
    }

    /** 账号里的引号与反斜杠不能跑出引号，变成别的登录设置。 */
    @Test
    void credentialsCannotInjectSettings() {
        DataForward f = forward();
        f.setMechanism("PLAIN");
        f.setUsername("u\" evil=\"1");
        f.setTls(true);
        Map<String, Object> s = KafkaForwardSender.settings(f, "p\\\";x");
        assertThat(s).containsEntry("security.protocol", "SASL_SSL").containsEntry("sasl.mechanism", "PLAIN");
        JaasContext jaas = JaasContext.loadClientContext(Map.of("sasl.jaas.config", new Password((String) s.get("sasl.jaas.config"))));
        assertThat(jaas.configurationEntries()).hasSize(1);
        assertThat(jaas.configurationEntries().getFirst().getOptions().get("username")).hasToString("u\" evil=\"1");
        assertThat(jaas.configurationEntries().getFirst().getOptions().get("password")).hasToString("p\\\";x");
        assertThat(jaas.configurationEntries().getFirst().getOptions()).hasSize(2);
    }

    /** 配置改了就换新连接，闲置的会关闭。 */
    @Test
    void connectionsFollowVersionAndIdle() {
        java.util.List<String> closed = new java.util.ArrayList<>();
        Connections<String> pool = new Connections<>(closed::add);
        try (var a = pool.acquire(1, 1, () -> "v1")) {
            try (var b = pool.acquire(1, 2, () -> "v2")) {
                assertThat(b.get()).isEqualTo("v2");
                assertThat(closed).as("还在用，不能关").isEmpty();
            }
        }
        assertThat(closed).containsExactly("v1");
        try (var c = pool.acquire(1, 2, () -> "v3")) {
            assertThat(c.get()).isEqualTo("v2");
            c.discard();
            c.discard();
        }
        assertThat(closed).containsExactly("v1", "v2");
        pool.acquire(1, 2, () -> "v4").close();
        pool.closeIdle(Duration.ofHours(1));
        assertThat(pool.size()).isEqualTo(1);
        pool.closeIdle(Duration.ofNanos(-1));
        assertThat(closed).containsExactly("v1", "v2", "v4");
    }
}
