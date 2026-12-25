package dev.conduit.server.forward.sender;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient;
import com.hivemq.client.mqtt.mqtt3.Mqtt3ClientBuilder;
import com.hivemq.client.mqtt.mqtt3.exceptions.Mqtt3ConnAckException;
import com.hivemq.client.mqtt.mqtt3.message.connect.connack.Mqtt3ConnAck;
import com.hivemq.client.mqtt.mqtt3.message.connect.connack.Mqtt3ConnAckReturnCode;
import dev.conduit.server.forward.DataForward;
import dev.conduit.server.webhook.WebhookHttpClient;
import dev.conduit.server.webhook.WebhookHttpClient.Result;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * 转发到客户的 MQTT 服务器（V0.7-B 第二批）：MQTT 3.1.1（各家都支持），每条数据一条 QoS 1 消息，全部收到确认才算成功。
 * 主题里的 {@code {deviceKey}}、{@code {productKey}} 换成这条数据的值。先解析并检查地址，再直接连检查过的 IP；不自动重连，
 * 断开后下次发送重新解析、重新检查。
 */
@Component
public class MqttForwardSender implements ForwardSender {

    /** 建立连接的三段上限：TCP、TLS、等对方应答；合计小于 {@link #READY}，否则放弃之后连接还会建立起来。 */
    private static final int TCP_SECONDS = 3;
    private static final int TLS_SECONDS = 4;
    private static final int CONNACK_SECONDS = 4;
    private static final Duration READY = Duration.ofSeconds(12);
    /** 一批从开始到全部确认的上限；须明显小于认领租约。 */
    private static final Duration DEADLINE = Duration.ofSeconds(20);

    /** 一条连接；{@code ready} 在握手成功后完成。 */
    private record Client(Mqtt3AsyncClient mqtt, CompletableFuture<Mqtt3ConnAck> ready) {
    }

    /** 解析失败，包成运行时异常带出工厂方法。 */
    private static final class UnresolvedException extends RuntimeException {
        private UnresolvedException(UnknownHostException cause) {
            super(cause);
        }
    }

    private final WebhookHttpClient network;
    private final ObjectMapper json;
    private final Connections<Client> clients = new Connections<>(MqttForwardSender::release);

    public MqttForwardSender(WebhookHttpClient network, ObjectMapper json) {
        this.network = network;
        this.json = json;
    }

    @Override
    public DataForward.Type type() {
        return DataForward.Type.MQTT;
    }

    @Override
    public Result send(DataForward f, Credentials c, Batch b) {
        long started = System.nanoTime();
        try (Connections<Client>.Lease lease = clients.acquire(f.getId(), f.getVersion(), () -> open(f, c))) {
            try {
                deliver(lease.get(), f.getTopic(), b, started + DEADLINE.toNanos());
                return new Result(null, null, elapsed(started));
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                lease.discard();
                return new Result(null, classify(e), elapsed(started));
            }
        } catch (RuntimeException e) {
            return new Result(null, classify(e), elapsed(started));
        }
    }

    /** 断开；还在连接中的等它连上再断：连接中途调用 disconnect 不起作用，连接会在没人管的情况下一直保持。 */
    private static void release(Client c) {
        c.ready().whenComplete((ack, e) -> {
            if (e == null) {
                c.mqtt().disconnect();
            }
        });
    }

    private void deliver(Client client, String topic, Batch b, long until) throws Exception {
        client.ready().get(READY.toMillis(), TimeUnit.MILLISECONDS);
        List<CompletableFuture<?>> sent = new ArrayList<>(b.records().size());
        for (String record : b.records()) {
            sent.add(client.mqtt().publishWith().topic(topic(topic, json.readTree(record))).qos(MqttQos.AT_LEAST_ONCE)
                    .payload(record.getBytes(StandardCharsets.UTF_8)).send());
        }
        CompletableFuture.allOf(sent.toArray(CompletableFuture[]::new))
                .get(Math.max(1, until - System.nanoTime()), TimeUnit.NANOSECONDS);
    }

    /** 代入主题；Key 的字符规则不含通配符与斜杠。 */
    static String topic(String template, JsonNode record) {
        return template.replace("{deviceKey}", record.path("deviceKey").asText())
                .replace("{productKey}", record.path("productKey").asText());
    }

    private Client open(DataForward f, Credentials c) {
        int colon = f.getServers().lastIndexOf(':');
        String host = f.getServers().substring(0, colon);
        String literal = host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        InetSocketAddress address;
        try {
            // 有多个地址时每次随机取一个，一个不通时重试能换到别的
            InetAddress[] ips = network.resolvePermitted(literal, !f.getTls());
            InetAddress ip = ips[ThreadLocalRandom.current().nextInt(ips.length)];
            // 带上原主机名：TLS 按它校验证书；IP 已确定，客户端不会再解析
            address = new InetSocketAddress(InetAddress.getByAddress(literal, ip.getAddress()),
                    Integer.parseInt(f.getServers().substring(colon + 1)));
        } catch (UnknownHostException e) {
            throw new UnresolvedException(e);
        }
        // 每条连接一个随机编号：几台 server 同时连接时不会互相踢下线
        Mqtt3ClientBuilder builder = MqttClient.builder().useMqttVersion3()
                .identifier("fwd-" + f.getId() + "-" + UUID.randomUUID().toString().substring(0, 8)).serverAddress(address)
                .transportConfig().mqttConnectTimeout(CONNACK_SECONDS, TimeUnit.SECONDS)
                .socketConnectTimeout(TCP_SECONDS, TimeUnit.SECONDS).applyTransportConfig();
        if (f.getTls()) {
            builder = builder.sslConfig(MqttClientSslConfig.builder().handshakeTimeout(TLS_SECONDS, TimeUnit.SECONDS).build());
        }
        if (f.getUsername() != null) {
            var auth = builder.simpleAuth().username(f.getUsername());
            builder = c.password() == null ? auth.applySimpleAuth()
                    : auth.password(c.password().getBytes(StandardCharsets.UTF_8)).applySimpleAuth();
        }
        Mqtt3AsyncClient mqtt = builder.buildAsync();
        return new Client(mqtt, mqtt.connectWith().cleanSession(true).keepAlive(30).send());
    }

    private static String classify(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof Mqtt3ConnAckException refused) {
                Mqtt3ConnAckReturnCode code = refused.getMqttMessage().getReturnCode();
                return code == Mqtt3ConnAckReturnCode.BAD_USER_NAME_OR_PASSWORD || code == Mqtt3ConnAckReturnCode.NOT_AUTHORIZED
                        ? AUTH_FAILED : REJECTED;
            }
            if (t instanceof java.util.concurrent.TimeoutException || t instanceof io.netty.channel.ConnectTimeoutException) {
                return WebhookHttpClient.TIMEOUT;
            }
        }
        return WebhookHttpClient.classify(e);
    }

    private static int elapsed(long started) {
        return (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    @Override
    public void closeIdle(Duration idle) {
        clients.closeIdle(idle);
    }

    @Override
    public void close(long forwardId) {
        clients.close(forwardId);
    }

    @PreDestroy
    void shutdown() {
        clients.closeIdle(Duration.ofNanos(-1));
    }
}
