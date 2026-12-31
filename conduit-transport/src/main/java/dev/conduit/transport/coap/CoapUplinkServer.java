package dev.conduit.transport.coap;

import dev.conduit.transport.http.DeviceAuthenticator;
import dev.conduit.transport.http.HttpUplinkParser;
import dev.conduit.transport.mqtt.SharedBatcher;
import io.micrometer.core.instrument.MeterRegistry;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.CoapServer;
import org.eclipse.californium.core.config.CoapConfig;
import org.eclipse.californium.core.network.CoapEndpoint;
import org.eclipse.californium.core.server.resources.Resource;
import org.eclipse.californium.elements.config.CertificateAuthenticationMode;
import org.eclipse.californium.elements.config.Configuration;
import org.eclipse.californium.elements.util.SslContextUtil;
import org.eclipse.californium.scandium.DTLSConnector;
import org.eclipse.californium.scandium.config.DtlsConfig;
import org.eclipse.californium.scandium.config.DtlsConfig.DtlsRole;
import org.eclipse.californium.scandium.config.DtlsConnectorConfig;
import org.eclipse.californium.scandium.dtls.CertificateType;
import org.eclipse.californium.scandium.dtls.SignatureAndHashAlgorithm;
import org.eclipse.californium.scandium.dtls.SignatureAndHashAlgorithm.HashAlgorithm;
import org.eclipse.californium.scandium.dtls.SignatureAndHashAlgorithm.SignatureAlgorithm;
import org.eclipse.californium.scandium.dtls.cipher.CipherSuite;
import org.eclipse.californium.scandium.dtls.x509.SingleCertificateProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * CoAP 服务（V1.1-D）：不加密端口总是监听；证书与私钥文件都在时另开 DTLS 端口，只验证平台、不要求设备有证书。
 * 换证书后要重启。
 */
public final class CoapUplinkServer implements SmartLifecycle {

    static {
        CoapConfig.register();
        DtlsConfig.register();
        SameRequestDeduplicator.install();
    }

    private static final Logger log = LoggerFactory.getLogger(CoapUplinkServer.class);

    private final CoapUplinkProperties props;
    private final DeviceAuthenticator authenticator;
    private final SharedBatcher batcher;
    private final MeterRegistry meters;
    private CoapServer server;
    private ExecutorService workers;
    private ScheduledExecutorService timer;

    public CoapUplinkServer(CoapUplinkProperties props, DeviceAuthenticator authenticator, SharedBatcher batcher,
                            MeterRegistry meters) {
        this.props = props;
        this.authenticator = authenticator;
        this.batcher = batcher;
        this.meters = meters;
    }

    /** 不带说明页与资源清单：伪造来源地址的小请求换来大回复，会被拿去放大攻击别人。 */
    private static final class QuietServer extends CoapServer {
        QuietServer(Configuration config) {
            super(config);
            getRoot().getChildren().stream().toList().forEach(getRoot()::delete);
        }

        @Override
        protected Resource createRoot() {
            return new CoapResource("", false);
        }
    }

    @Override
    public synchronized void start() {
        Configuration config = Configuration.createStandardWithoutFile();
        config.set(CoapConfig.MAX_RESOURCE_BODY_SIZE, HttpUplinkParser.MAX_BODY_BYTES);
        // 为识别重传而记住每个请求的时间，缺省 247 秒：每秒几百个请求就会占满内存，连带停掉 MQTT。
        // 设备重传最多持续约 30 秒；更晚的重复按时刻覆盖，无害
        config.set(CoapConfig.EXCHANGE_LIFETIME, 30, TimeUnit.SECONDS);
        config.set(CoapConfig.MARK_AND_SWEEP_INTERVAL, 5, TimeUnit.SECONDS);
        config.set(CoapConfig.BLOCKWISE_STATUS_LIFETIME, 60, TimeUnit.SECONDS);
        workers = Executors.newVirtualThreadPerTaskExecutor();
        timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("coap-timer").daemon().factory());
        server = new QuietServer(config);
        server.add(new CoapUplinkResource(authenticator, batcher, props, Clock.systemUTC(), meters, workers, timer));
        server.addEndpoint(CoapEndpoint.builder().setConfiguration(config)
                .setInetSocketAddress(new InetSocketAddress(props.port())).build());
        boolean encrypted = addEncrypted(config);
        server.start();
        log.info("Receiving CoAP uploads on UDP {}{}", props.port(),
                encrypted ? " and " + props.tlsPort() + " (DTLS)" : ", DTLS is off");
    }

    /** 库缺省只收 P-256 椭圆曲线证书，常见的 RSA 证书要明确列出来，而且只能列这张证书用得上的；CCM_8 是小设备常用的。 */
    static DtlsConnectorConfig.Builder algorithms(DtlsConnectorConfig.Builder builder, boolean rsa) {
        builder.set(DtlsConfig.DTLS_RECOMMENDED_CIPHER_SUITES_ONLY, false)
                .set(DtlsConfig.DTLS_RECOMMENDED_SIGNATURE_AND_HASH_ALGORITHMS_ONLY, false)
                .set(DtlsConfig.DTLS_SIGNATURE_AND_HASH_ALGORITHMS, List.of(
                        SignatureAndHashAlgorithm.SHA256_WITH_ECDSA, SignatureAndHashAlgorithm.SHA384_WITH_ECDSA,
                        SignatureAndHashAlgorithm.SHA256_WITH_RSA,
                        new SignatureAndHashAlgorithm(HashAlgorithm.SHA384, SignatureAlgorithm.RSA),
                        new SignatureAndHashAlgorithm(HashAlgorithm.SHA512, SignatureAlgorithm.RSA)));
        return builder.set(DtlsConfig.DTLS_CIPHER_SUITES, rsa
                ? List.of(CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
                        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384)
                : List.of(CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
                        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
                        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_CCM_8,
                        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_CCM));
    }

    /** 有证书时加上加密端口。证书不能用只记错误：不能因此让整个 transport 起不来，MQTT 也跟着停。 */
    private boolean addEncrypted(Configuration config) {
        Path certificate = Path.of(props.certificate());
        Path privateKey = Path.of(props.privateKey());
        if (!Files.isRegularFile(certificate) || !Files.isRegularFile(privateKey)) {
            return false;
        }
        // 两个文件合起来就是库认识的一份 PEM；按文件名读的方法只认 .pem 后缀
        try (InputStream pem = new ByteArrayInputStream((Files.readString(privateKey) + "\n"
                + Files.readString(certificate)).getBytes(StandardCharsets.UTF_8))) {
            SslContextUtil.Credentials credentials = SslContextUtil.loadPemCredentials(pem);
            DtlsConnectorConfig dtls = algorithms(DtlsConnectorConfig.builder(config),
                    "RSA".equals(credentials.getPrivateKey().getAlgorithm()))
                    .setAddress(new InetSocketAddress(props.tlsPort()))
                    .set(DtlsConfig.DTLS_ROLE, DtlsRole.SERVER_ONLY)
                    .set(DtlsConfig.DTLS_CLIENT_AUTHENTICATION_MODE, CertificateAuthenticationMode.NONE)
                    // 设备睡醒后地址常变：用连接编号认会话，不用重新握手
                    .set(DtlsConfig.DTLS_CONNECTION_ID_LENGTH, 6)
                    .setCertificateIdentityProvider(new SingleCertificateProvider(credentials.getPrivateKey(),
                            credentials.getCertificateChain(), CertificateType.X_509))
                    .build();
            server.addEndpoint(CoapEndpoint.builder().setConfiguration(config)
                    .setConnector(new DTLSConnector(dtls)).build());
            return true;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            log.error("Cannot use the certificate {} for CoAP, encrypted uploads are off: {}", certificate, e.toString());
            return false;
        }
    }

    @Override
    public synchronized void stop() {
        if (server != null) {
            server.destroy();
            timer.shutdownNow();
            workers.shutdownNow();
            server = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return server != null;
    }
}
