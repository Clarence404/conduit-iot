package dev.conduit.collector;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.Mqtt5ClientBuilder;
import com.hivemq.client.mqtt.mqtt5.message.subscribe.suback.Mqtt5SubAckReasonCode;
import dev.conduit.collector.store.FileQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 采集程序入口（V1.1-B）：以网关身份连接平台，断线自动重连；主线程按固定节奏发送本地数据、报告状态、检查配置。
 * 平台连不上时照常采集，数据留在本地。
 */
public final class CollectorApplication {

    private static final Logger log = LoggerFactory.getLogger(CollectorApplication.class);
    /** 补传时两批之间的间隔：每秒最多约 4,000 条，不让恢复的那一刻冲击平台。 */
    private static final long SEND_PAUSE_MILLIS = 50;
    private static final long CONFIG_CHECK_MILLIS = TimeUnit.MINUTES.toMillis(1);
    private static final long STATUS_MILLIS = TimeUnit.MINUTES.toMillis(1);

    private CollectorApplication() {
    }

    public static void main(String[] args) throws Exception {
        CollectorSettings settings;
        try {
            settings = CollectorSettings.load(Path.of("collector.properties"), System.getenv());
        } catch (IllegalArgumentException e) {
            log.error(e.getMessage());
            System.exit(2);
            return;
        }
        log.info("Starting collector {}", settings);
        run(settings);
    }

    /** 按设置运行，不返回；线程被中断时结束。 */
    public static void run(CollectorSettings s) throws Exception {
        String prefix = "conduit/" + s.productKey() + "/" + s.deviceKey() + "/";
        AtomicReference<Mqtt5AsyncClient> client = new AtomicReference<>();
        Uplink uplink = (suffix, payload) -> {
            Mqtt5AsyncClient c = client.get();
            if (c == null || !c.getState().isConnected()) {
                return false;
            }
            c.publishWith().topic(prefix + suffix).qos(MqttQos.AT_LEAST_ONCE).payload(payload).send()
                    .whenComplete((r, e) -> {
                        if (e != null) {
                            log.debug("Publishing to {} failed: {}", suffix, e.toString());
                        }
                    });
            return true;
        };
        FileQueue queue = new FileQueue(s.dataDir().resolve("queue"), s.maxBytes(), s.maxAge());
        Collector collector = new Collector(uplink, s.dataDir(), queue,
                Collector.drivers(s.dataDir(), s.deviceKey(), s.opcuaAccounts()));
        client.set(connect(s, prefix, collector, client));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            collector.close();
            try {
                client.get().disconnect().get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.debug("Disconnect failed: {}", e.toString());
            }
            try {
                queue.close();
            } catch (java.io.IOException e) {
                log.warn("Closing local data failed: {}", e.toString());
            }
        }, "shutdown"));

        long nextSync = 0;
        long nextStatus = 0;
        long nextConfig = System.currentTimeMillis() + CONFIG_CHECK_MILLIS;
        while (true) {
            long now = System.currentTimeMillis();
            try {
                collector.send(now);
                if (now >= nextSync) {
                    queue.sync();
                    collector.reportStatus(now >= nextStatus);
                    nextStatus = now >= nextStatus ? now + STATUS_MILLIS : nextStatus;
                    nextSync = now + 1000;
                }
                if (now >= nextConfig) {
                    collector.requestConfig();
                    nextConfig = now + CONFIG_CHECK_MILLIS;
                }
            } catch (java.io.IOException | RuntimeException e) {
                log.error("Sending failed, will retry", e);
                Thread.sleep(1000);
            }
            Thread.sleep(SEND_PAUSE_MILLIS);
        }
    }

    private static Mqtt5AsyncClient connect(CollectorSettings s, String prefix, Collector collector,
                                            AtomicReference<Mqtt5AsyncClient> ref) throws Exception {
        Mqtt5ClientBuilder builder = MqttClient.builder().useMqttVersion5().identifier(s.deviceKey())
                .serverHost(s.host()).serverPort(s.port()).automaticReconnectWithDefaultConfig()
                .simpleAuth().username(s.deviceKey()).password(s.secret().getBytes(StandardCharsets.UTF_8)).applySimpleAuth()
                .addDisconnectedListener(c -> {
                    collector.onDisconnected();
                    log.warn("Not connected to the platform, collecting to local storage: {}", c.getCause().getMessage());
                })
                .addConnectedListener(c -> ref.get().subscribeWith().topicFilter(prefix + "down/#")
                        .qos(MqttQos.AT_LEAST_ONCE)
                        .callback(m -> collector.onMessage(m.getTopic().toString().substring(prefix.length()),
                                m.getPayloadAsBytes()))
                        .send().whenComplete((ack, e) -> {
                            if (e != null || ack.getReasonCodes().stream().anyMatch(Mqtt5SubAckReasonCode::isError)) {
                                log.warn("Cannot subscribe, reconnecting");
                                ref.get().disconnect();
                                return;
                            }
                            log.info("Connected to the platform");
                            collector.onConnected();
                        }));
        if (s.tls()) {
            builder = builder.sslConfig(ssl(s.caFile()));
        }
        Mqtt5AsyncClient client = builder.buildAsync();
        ref.set(client);
        client.connectWith().cleanStart(false).sessionExpiryInterval(3600).send();
        return client;
    }

    private static MqttClientSslConfig ssl(String caFile) throws Exception {
        if (caFile.isEmpty()) {
            return MqttClientSslConfig.builder().build();
        }
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        try (InputStream in = Files.newInputStream(Path.of(caFile))) {
            int i = 0;
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("ca" + i++, c);
            }
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return MqttClientSslConfig.builder().trustManagerFactory(factory).build();
    }
}
