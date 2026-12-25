package dev.conduit.server.forward.sender;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.forward.DataForward;
import dev.conduit.server.forward.sender.ForwardSender.Batch;
import dev.conduit.server.forward.sender.ForwardSender.Credentials;
import dev.conduit.server.webhook.WebhookHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** MQTT 转发，对着只会应答连接与 QoS 1 发布的假服务器。 */
class MqttForwardSenderTest {

    private static final Batch BATCH = new Batch("b-1", "telemetry", "huadong", List.of(
            "{\"deviceKey\":\"d1\",\"productKey\":\"p1\",\"ts\":1}", "{\"deviceKey\":\"d2\",\"productKey\":\"p1\",\"ts\":2}"));

    private final WebhookHttpClient network = mock(WebhookHttpClient.class);
    private final MqttForwardSender sender = new MqttForwardSender(network, new ObjectMapper());
    private final List<String> published = new CopyOnWriteArrayList<>();
    private final List<String> connects = new CopyOnWriteArrayList<>();
    private final AtomicInteger connections = new AtomicInteger();
    private volatile int returnCode;
    private volatile boolean dropOnPublish;
    private volatile int connackDelayMs;
    private final AtomicInteger closed = new AtomicInteger();
    private ServerSocket server;

    @BeforeEach
    void setUp() throws Exception {
        server = new ServerSocket(0, 50, InetAddress.getByName("localhost"));
        Thread.ofPlatform().daemon().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    connections.incrementAndGet();
                    Thread.ofPlatform().daemon().start(() -> serve(s));
                } catch (IOException e) {
                    return;
                }
            }
        });
        when(network.resolvePermitted(eq("broker.test"), anyBoolean()))
                .thenReturn(new InetAddress[]{InetAddress.getByName("localhost")});
        var c = WebhookHttpClient.BlockedAddressException.class.getDeclaredConstructor();
        c.setAccessible(true);
        when(network.resolvePermitted(eq("internal.test"), anyBoolean())).thenThrow(c.newInstance());
    }

    @AfterEach
    void tearDown() throws Exception {
        sender.shutdown();
        server.close();
    }

    private void serve(Socket s) {
        try (s) {
            DataInputStream in = new DataInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            while (true) {
                int type = in.readUnsignedByte();
                int length = 0;
                for (int shift = 0; ; shift += 7) {
                    int b = in.readUnsignedByte();
                    length |= (b & 0x7f) << shift;
                    if ((b & 0x80) == 0) {
                        break;
                    }
                }
                byte[] body = new byte[length];
                in.readFully(body);
                switch (type >> 4) {
                    case 1 -> {
                        connects.add(new String(body, StandardCharsets.ISO_8859_1));
                        Thread.sleep(connackDelayMs);
                        out.write(new byte[]{0x20, 2, 0, (byte) returnCode});
                    }
                    case 3 -> {
                        if (dropOnPublish) {
                            return;
                        }
                        int topic = (body[0] & 0xff) << 8 | body[1] & 0xff;
                        published.add(new String(body, 2, topic, StandardCharsets.UTF_8) + " "
                                + new String(body, topic + 4, body.length - topic - 4, StandardCharsets.UTF_8));
                        out.write(new byte[]{0x40, 2, body[topic + 2], body[topic + 3]});
                    }
                    case 12 -> out.write(new byte[]{(byte) 0xd0, 0});
                    default -> {
                        return;
                    }
                }
                out.flush();
            }
        } catch (IOException | InterruptedException e) {
            // 客户端断开
        } finally {
            closed.incrementAndGet();
        }
    }

    private DataForward forward(String host) {
        DataForward f = new DataForward();
        f.setId(7L);
        f.setVersion(1);
        f.setServers(host + ":" + server.getLocalPort());
        f.setTopic("site/{productKey}/{deviceKey}");
        f.setTls(false);
        f.setUsername("acme");
        return f;
    }

    /** 每条一条消息，主题按这条数据代入，正文不变；连接复用。 */
    @Test
    void publishesEachRecordToItsTopic() {
        Credentials c = new Credentials(null, null, null, "s3cret-pw");
        assertThat(sender.send(forward("broker.test"), c, BATCH).error()).isNull();
        assertThat(published).containsExactlyInAnyOrder("site/p1/d1 " + BATCH.records().get(0), "site/p1/d2 " + BATCH.records().get(1));
        assertThat(connects.getFirst()).contains("MQTT").contains("acme").contains("s3cret-pw");
        assertThat(sender.send(forward("broker.test"), c, BATCH).ok()).isTrue();
        assertThat(connections).hasValue(1);
        assertThat(c.toString()).doesNotContain("s3cret-pw");
    }

    @Test
    void reportsBadPasswordAndBlockedAddress() {
        returnCode = 4;
        assertThat(sender.send(forward("broker.test"), new Credentials(null, null, null, "x"), BATCH).error())
                .isEqualTo(ForwardSender.AUTH_FAILED);
        int before = connections.get();
        assertThat(sender.send(forward("internal.test"), new Credentials(null, null, null, null), BATCH).error())
                .isEqualTo(WebhookHttpClient.BLOCKED_ADDRESS);
        assertThat(connections).hasValue(before);
    }

    /** 应答来得太晚、发送方已放弃：连接建立后立即断开，不会没人管地一直保持。 */
    @Test
    void lateHandshakeDoesNotLeakConnection() throws Exception {
        connackDelayMs = 2500;
        Credentials c = new Credentials(null, null, null, null);
        Thread sending = Thread.ofPlatform().start(() -> sender.send(forward("broker.test"), c, BATCH));
        Thread.sleep(500);
        sending.interrupt();
        sending.join(2000);
        long until = System.nanoTime() + 8_000_000_000L;
        while (closed.get() == 0 && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertThat(connects).hasSize(1);
        assertThat(closed).hasValue(1);
        assertThat(published).isEmpty();
    }

    /** 没等到确认就断开算失败；下次重新连接。 */
    @Test
    void lostConnectionFailsAndReconnects() {
        dropOnPublish = true;
        Credentials c = new Credentials(null, null, null, null);
        var r = sender.send(forward("broker.test"), c, BATCH);
        assertThat(r.ok()).isFalse();
        assertThat(r.durationMs()).as("断开后立即失败，不等到超时").isLessThan(5000);
        dropOnPublish = false;
        assertThat(sender.send(forward("broker.test"), c, BATCH).error()).isNull();
        assertThat(published).hasSize(2);
    }
}
