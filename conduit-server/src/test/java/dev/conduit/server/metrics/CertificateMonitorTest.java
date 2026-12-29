package dev.conduit.server.metrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

import static org.assertj.core.api.Assertions.assertThat;

/** 从正在运行的加密入口读证书到期时间（V0.8-D）：自签证书也能读；连不上的入口没有指标，不影响其他入口。 */
class CertificateMonitorTest {

    private static final char[] PASSWORD = "changeit".toCharArray();

    @TempDir
    Path dir;

    @Test
    void exportsTheExpiryOfTheServedCertificate() throws Exception {
        Path store = dir.resolve("k.p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "a", "-keyalg", "RSA", "-dname", "CN=test", "-validity", "9",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", new String(PASSWORD))
                .redirectErrorStream(true).start();
        keytool.getInputStream().readAllBytes();
        assertThat(keytool.waitFor()).isZero();
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, PASSWORD);
        }
        KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, PASSWORD);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(managers.getKeyManagers(), null, null);

        try (SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofPlatform().daemon().start(() -> {
                try (SSLSocket s = (SSLSocket) server.accept()) {
                    s.startHandshake();
                    s.getInputStream().read();
                } catch (Exception ignored) {
                    // 客户端读完证书就断开
                }
            });
            String endpoint = "127.0.0.1:" + server.getLocalPort();
            SimpleMeterRegistry meters = new SimpleMeterRegistry();

            new CertificateMonitor("127.0.0.1:1, " + endpoint, meters).checkAll();

            long expected = ((X509Certificate) keys.getCertificate("a")).getNotAfter().getTime() / 1000;
            assertThat(meters.get("conduit.tls.certificate.expires").gauges()).singleElement().satisfies(g -> {
                assertThat(g.getId().getTag("endpoint")).isEqualTo(endpoint);
                assertThat(g.value()).isEqualTo(expected);
            });
        }
    }
}
