package dev.conduit.server.metrics;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 每小时连一次自己的加密入口，取正在使用的证书的到期时间，导出为 {@code conduit.tls.certificate.expires}（秒级时间戳），
 * 监控在到期前 14 天告警（V0.8-D）。从入口取而不是读证书文件：文件换了但服务没重新加载时也能发现。
 *
 * <p>只为读到期时间，不校验证书是否可信（可能是自签的），连接上不发送任何内容。取不到时保留上次的值；从没取到过则没有指标。
 */
@Component
public class CertificateMonitor {

    private static final int TIMEOUT_MILLIS = 5000;
    private static final Logger log = LoggerFactory.getLogger(CertificateMonitor.class);

    private final List<String> endpoints;
    private final MeterRegistry meters;
    private final Map<String, Long> expires = new ConcurrentHashMap<>();
    private ScheduledExecutorService timer;

    public CertificateMonitor(@Value("${conduit.tls.check-endpoints:}") String endpoints, MeterRegistry meters) {
        this.endpoints = Arrays.stream(endpoints.split(",")).map(String::trim).filter(e -> !e.isEmpty()).toList();
        this.meters = meters;
    }

    /** 配置了入口才启动；先等一分钟，让网页与 EMQX 都起来。 */
    @PostConstruct
    void start() {
        if (endpoints.isEmpty()) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("certificate-monitor").daemon().factory());
        timer.scheduleWithFixedDelay(this::checkAll, 60, 3600, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    /** 逐个检查；单个失败只记 WARN。 */
    void checkAll() {
        for (String endpoint : endpoints) {
            try {
                long at = expiry(endpoint);
                if (expires.put(endpoint, at) == null) {
                    Gauge.builder("conduit.tls.certificate.expires", () -> expires.get(endpoint))
                            .tag("endpoint", endpoint).description("Expiry of the certificate served by a TLS endpoint, unix seconds").register(meters);
                }
            } catch (Exception e) {
                log.warn("Could not read the certificate of {}: {}", endpoint, e.toString());
            }
        }
    }

    /** 与入口握手，返回它的证书到期时间（秒）。 */
    static long expiry(String endpoint) throws Exception {
        int colon = endpoint.lastIndexOf(':');
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{new AcceptAny()}, null);
        String host = endpoint.substring(0, colon);
        int port = Integer.parseInt(endpoint.substring(colon + 1));
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), TIMEOUT_MILLIS);
            raw.setSoTimeout(TIMEOUT_MILLIS);
            try (SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(raw, host, port, false)) {
                tls.startHandshake();
                return ((X509Certificate) tls.getSession().getPeerCertificates()[0]).getNotAfter().getTime() / 1000;
            }
        }
    }

    /** 接受任何证书：这里只读到期时间，不传数据，不能用于其他用途。 */
    private static final class AcceptAny extends X509ExtendedTrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, Socket socket) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, SSLEngine engine) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
