package dev.conduit.server.forward.sender;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.server.forward.DataForward;
import dev.conduit.server.webhook.WebhookHttpClient;
import dev.conduit.server.webhook.WebhookHttpClient.BlockedAddressException;
import dev.conduit.server.webhook.WebhookHttpClient.Result;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.GuardedKafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SslAuthenticationException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 转发到 Kafka（V0.7-B 第二批）：每条数据一条消息，键为 deviceKey，消息头带批次编号与租户编码；对方全部副本确认才算成功。
 * 只由固定的几项设置拼出客户端配置，不接受自由填写的参数（其中有些可以执行代码）。
 */
@Component
public class KafkaForwardSender implements ForwardSender {

    /** 一批从开始到全部确认的上限；须明显小于认领租约。 */
    private static final Duration DEADLINE = Duration.ofSeconds(20);
    /** 等确认期间发现有不允许的地址，至少再等这么久才放弃：数据所在的服务器可能是正常的那几台。 */
    private static final Duration BLOCKED_GRACE = Duration.ofSeconds(3);
    private static final int MAX_CLOSING = 2;

    /** 生产者与「最近是否被地址检查拦下」。 */
    private record Client(long forwardId, GuardedKafkaProducer producer, Guard guard) {
    }

    /** 连接前的地址检查；拦下的事实客户端只当作连不上，这里记住以便告诉用户真正的原因。 */
    private static final class Guard implements org.apache.kafka.clients.HostResolver {
        private final WebhookHttpClient network;
        private final boolean allowedOnly;
        private volatile String problem;

        private Guard(WebhookHttpClient network, boolean allowedOnly) {
            this.network = network;
            this.allowedOnly = allowedOnly;
        }

        @Override
        public java.net.InetAddress[] resolve(String host) throws java.net.UnknownHostException {
            try {
                return network.resolvePermitted(host, allowedOnly);
            } catch (java.net.UnknownHostException e) {
                problem = e instanceof BlockedAddressException ? WebhookHttpClient.BLOCKED_ADDRESS : WebhookHttpClient.DNS_FAILED;
                throw e;
            }
        }
    }

    private final WebhookHttpClient network;
    private final ObjectMapper json;
    /** 正在关闭的生产者数：关闭要等 IO 线程结束，对方有意拖延时可能很久，不能在发送线程或请求线程里等。 */
    private final Map<Long, AtomicInteger> closing = new ConcurrentHashMap<>();
    private final Connections<Client> clients = new Connections<>(this::closeInBackground);

    private final int maxBlockMs;

    @org.springframework.beans.factory.annotation.Autowired
    public KafkaForwardSender(WebhookHttpClient network, ObjectMapper json) {
        this(network, json, 8000);
    }

    /** @param maxBlockMs 等主题信息的上限（测试调小） */
    KafkaForwardSender(WebhookHttpClient network, ObjectMapper json, int maxBlockMs) {
        this.network = network;
        this.json = json;
        this.maxBlockMs = maxBlockMs;
    }

    @Override
    public DataForward.Type type() {
        return DataForward.Type.KAFKA;
    }

    @Override
    public Result send(DataForward f, Credentials c, Batch b) {
        long started = System.nanoTime();
        try (Connections<Client>.Lease lease = clients.acquire(f.getId(), f.getVersion(), () -> open(f, c))) {
            Client client = lease.get();
            try {
                client.guard().problem = null;
                deliver(client, f.getTopic(), b, started);
                return new Result(null, null, elapsed(started));
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                lease.discard();
                String problem = client.guard().problem;
                String error = classify(e);
                boolean unreachable = error.equals(WebhookHttpClient.TIMEOUT) || error.equals(WebhookHttpClient.CONNECT_FAILED);
                return new Result(null, unreachable && problem != null ? problem : error, elapsed(started));
            }
        } catch (RuntimeException e) {
            return new Result(null, classify(e), elapsed(started));
        }
    }

    private void deliver(Client client, String topic, Batch b, long started) throws Exception {
        long until = started + DEADLINE.toNanos();
        GuardedKafkaProducer producer = client.producer();
        // 先取一次主题信息：连不上时在这里就失败，否则每条都要等满一次超时
        producer.partitionsFor(topic);
        List<Future<RecordMetadata>> sent = new ArrayList<>(b.records().size());
        for (String record : b.records()) {
            ProducerRecord<String, byte[]> r = new ProducerRecord<>(topic, json.readTree(record).path("deviceKey").asText(),
                    record.getBytes(StandardCharsets.UTF_8));
            r.headers().add("id", b.id().getBytes(StandardCharsets.UTF_8)).add("event", b.event().getBytes(StandardCharsets.UTF_8))
                    .add("tenant", b.tenant().getBytes(StandardCharsets.UTF_8));
            Future<RecordMetadata> future = producer.send(r);
            if (future.isDone()) {
                future.get(); // 当场失败（超过大小、主题无权等）即停
            }
            if (System.nanoTime() > until) {
                throw new TimeoutException("batch deadline");
            }
            sent.add(future);
        }
        for (Future<RecordMetadata> future : sent) {
            await(future, client.guard(), started);
        }
    }

    /** 等确认；期间发现对方要平台去连不允许的地址，提前失败，不等到超时。 */
    private static void await(Future<RecordMetadata> future, Guard guard, long started) throws Exception {
        while (true) {
            try {
                future.get(200, TimeUnit.MILLISECONDS);
                return;
            } catch (java.util.concurrent.TimeoutException e) {
                long waited = System.nanoTime() - started;
                if (waited > DEADLINE.toNanos()
                        || waited > BLOCKED_GRACE.toNanos() && WebhookHttpClient.BLOCKED_ADDRESS.equals(guard.problem)) {
                    throw e;
                }
            }
        }
    }

    private void closeInBackground(Client c) {
        AtomicInteger n = closing.computeIfAbsent(c.forwardId(), k -> new AtomicInteger());
        n.incrementAndGet();
        Thread.ofPlatform().daemon().name("forward-kafka-close").start(() -> {
            try {
                c.producer().close(Duration.ZERO);
            } finally {
                n.decrementAndGet();
            }
        });
    }

    private Client open(DataForward f, Credentials c) {
        AtomicInteger stuck = closing.get(f.getId());
        if (stuck != null && stuck.get() >= MAX_CLOSING) {
            throw new TimeoutException("previous connections still closing");
        }
        Guard guard = new Guard(network, !f.getTls());
        java.net.UnknownHostException unresolved = null;
        for (String host : GuardedKafkaProducer.hosts(f.getServers())) {
            try {
                guard.resolve(host);
                unresolved = null;
                break;
            } catch (java.net.UnknownHostException e) {
                unresolved = e;
            }
        }
        if (unresolved != null) {
            throw new java.io.UncheckedIOException(unresolved);
        }
        Map<String, Object> settings = settings(f, c.password());
        settings.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, maxBlockMs);
        return new Client(f.getId(), GuardedKafkaProducer.create(settings, guard), guard);
    }

    static Map<String, Object> settings(DataForward f, String password) {
        Map<String, Object> s = new HashMap<>();
        s.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, f.getServers());
        s.put(ProducerConfig.CLIENT_ID_CONFIG, "conduit-forward-" + f.getId());
        s.put(ProducerConfig.ACKS_CONFIG, "all");
        s.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, false);
        s.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "gzip");
        s.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        s.put(ProducerConfig.BUFFER_MEMORY_CONFIG, 16L * 1024 * 1024);
        // 单条能有多大由对方的服务器决定，客户端这边只防离谱
        s.put(ProducerConfig.MAX_REQUEST_SIZE_CONFIG, 8 * 1024 * 1024);
        s.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 8000);
        s.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 15000);
        s.put(ProducerConfig.SOCKET_CONNECTION_SETUP_TIMEOUT_MS_CONFIG, 3000);
        s.put(ProducerConfig.RECONNECT_BACKOFF_MAX_MS_CONFIG, 1000);
        s.put("enable.metrics.push", false);
        boolean login = f.getUsername() != null;
        s.put("security.protocol", (login ? "SASL_" : "") + (f.getTls() ? "SSL" : "PLAINTEXT"));
        if (login) {
            String module = f.getMechanism().startsWith("SCRAM") ? "org.apache.kafka.common.security.scram.ScramLoginModule"
                    : "org.apache.kafka.common.security.plain.PlainLoginModule";
            s.put("sasl.mechanism", f.getMechanism());
            s.put("sasl.jaas.config", module + " required username=" + quoted(f.getUsername()) + " password="
                    + quoted(password == null ? "" : password) + ";");
        }
        return s;
    }

    /** JAAS 字符串：转义反斜杠与引号，账号里的内容不能跑出引号变成别的设置（控制字符保存时已拒绝）。 */
    static String quoted(String v) {
        return '"' + v.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    private static String classify(Throwable e) {
        String error = null;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SslAuthenticationException) {
                return WebhookHttpClient.TLS_FAILED;
            }
            if (t instanceof AuthenticationException) {
                return AUTH_FAILED;
            }
            if (t instanceof UnknownTopicOrPartitionException || t instanceof InvalidTopicException) {
                return TOPIC_NOT_FOUND;
            }
            if (t instanceof AuthorizationException || t instanceof RecordTooLargeException) {
                return REJECTED;
            }
            if (t instanceof TimeoutException || t instanceof java.util.concurrent.TimeoutException) {
                error = WebhookHttpClient.TIMEOUT;
            }
        }
        return error != null ? error : e instanceof ExecutionException ? REJECTED : WebhookHttpClient.classify(e);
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
