package dev.conduit.transport.coap;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.PublishResult;
import dev.conduit.common.message.RawMessage;
import dev.conduit.transport.http.DeviceAuthenticator;
import dev.conduit.transport.http.HttpUplinkProperties;
import dev.conduit.transport.mqtt.SharedBatcher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapResponse;
import org.eclipse.californium.core.coap.CoAP.ResponseCode;
import org.eclipse.californium.core.coap.MediaTypeRegistry;
import org.eclipse.californium.core.coap.Request;
import org.eclipse.californium.core.network.CoapEndpoint;
import org.eclipse.californium.core.network.serialization.UdpDataSerializer;
import org.eclipse.californium.elements.config.Configuration;
import org.eclipse.californium.elements.util.SslContextUtil;
import org.eclipse.californium.scandium.DTLSConnector;
import org.eclipse.californium.scandium.config.DtlsConfig;
import org.eclipse.californium.scandium.config.DtlsConfig.DtlsRole;
import org.eclipse.californium.scandium.config.DtlsConnectorConfig;
import org.eclipse.californium.scandium.dtls.x509.StaticNewAdvancedCertificateVerifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** CoAP 上报（V1.1-D），用真实的 UDP 收发：写入总线后才回复成功、各种拒绝、分块、加密。 */
class CoapUplinkServerTest {

    private static final String ONE = "{\"ts\":1760400000000,\"params\":{\"temp\":23.5}}";

    @TempDir
    Path dir;
    private final MessageBus bus = mock(MessageBus.class);
    private final List<RawMessage> written = new CopyOnWriteArrayList<>();
    private volatile boolean busDown;
    private volatile long busDelay;
    private SharedBatcher batcher;
    private CoapUplinkServer server;
    private int port;
    private int tlsPort;

    private void start(int maxConcurrent, Duration timeout) throws Exception {
        when(bus.publish(anyList())).thenAnswer(call -> {
            Thread.sleep(busDelay);
            if (busDown) {
                throw new IllegalStateException("redis down");
            }
            List<RawMessage> messages = call.getArgument(0);
            written.addAll(messages);
            return messages.stream().map(m -> PublishResult.ok("1-0")).toList();
        });
        batcher = new SharedBatcher(bus, 64, Duration.ofMillis(1), Duration.ofMillis(20));
        HttpUplinkProperties auth = new HttpUplinkProperties(true, "http://x", "t", 256, 3,
                Duration.ofMillis(400), Duration.ofMinutes(1), Duration.ofMinutes(10));
        port = freePort();
        tlsPort = freePort();
        server = new CoapUplinkServer(new CoapUplinkProperties(true, port, tlsPort, dir.resolve("tls.crt").toString(),
                dir.resolve("tls.key").toString(), maxConcurrent, timeout), new DeviceAuthenticator((key, secret) -> {
            if ("down".equals(key + "")) {
                throw new IllegalStateException("server down");
            }
            return "good".equals(secret) ? Optional.of("pk1") : Optional.empty();
        }, auth, Clock.systemUTC()), batcher, new SimpleMeterRegistry());
        server.start();
    }

    private static int freePort() throws Exception {
        try (DatagramSocket s = new DatagramSocket(0)) {
            return s.getLocalPort();
        }
    }

    @AfterEach
    void close() {
        if (server != null) {
            server.stop();
            batcher.close();
        }
    }

    private CoapResponse post(String key, String secret, String body) throws Exception {
        CoapClient client = new CoapClient("coap://127.0.0.1:" + port + "/device-data?key=" + key + "&secret=" + secret);
        client.setTimeout(8000L);
        try {
            return client.post(body, MediaTypeRegistry.APPLICATION_JSON);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void storesBeforeAnsweringAndKeepsTheAnswerShort() throws Exception {
        start(8, Duration.ofSeconds(3));
        CoapResponse r = post("dev1", "good", ONE);
        assertThat(r.getCode()).isEqualTo(ResponseCode.CHANGED);
        assertThat(r.getPayload()).isEmpty();
        assertThat(written).singleElement().satisfies(m -> {
            assertThat(m.deviceKey()).isEqualTo("dev1");
            assertThat(m.productKey()).isEqualTo("pk1");
            assertThat(new String(m.payload())).isEqualTo(ONE);
            assertThat(m.attributes()).containsEntry("via", "coap");
        });
        CoapResponse some = post("dev1", "good", "[" + ONE + ",5]");
        assertThat(some.getCode()).isEqualTo(ResponseCode.CHANGED);
        assertThat(some.getResponseText()).contains("\"received\":1").contains("NOT_AN_OBJECT");
    }

    @Test
    void refusesWithTheRightCodes() throws Exception {
        start(8, Duration.ofSeconds(3));
        assertThat(post("dev1", "bad", ONE).getCode()).isEqualTo(ResponseCode.UNAUTHORIZED);
        CoapClient anonymous = new CoapClient("coap://127.0.0.1:" + port + "/device-data");
        assertThat(anonymous.post(ONE, 50).getCode()).isEqualTo(ResponseCode.UNAUTHORIZED);
        anonymous.shutdown();
        assertThat(post("dev2", "good", "nonsense").getCode()).isEqualTo(ResponseCode.BAD_REQUEST);
        assertThat(post("down", "good", ONE).getCode()).isEqualTo(ResponseCode.SERVICE_UNAVAILABLE);
        // 每秒 3 个，连发 8 个一定会超
        List<ResponseCode> codes = new CopyOnWriteArrayList<>();
        for (int i = 0; i < 8; i++) {
            codes.add(post("dev3", "good", ONE).getCode());
        }
        assertThat(codes).contains(ResponseCode.CHANGED, ResponseCode.TOO_MANY_REQUESTS);
        assertThat(written).allSatisfy(m -> assertThat(m.deviceKey()).isEqualTo("dev3"));
    }

    /** 200 条约 30 KB，分成很多块发过来；超过 256 KB 直接拒绝。 */
    @Test
    void acceptsBlockwiseBodiesUpToTheLimit() throws Exception {
        start(8, Duration.ofSeconds(3));
        String many = "[" + String.join(",", java.util.Collections.nCopies(200,
                "{\"ts\":1760400000000,\"params\":{\"temp\":23.5,\"note\":\"" + "x".repeat(100) + "\"}}")) + "]";
        assertThat(post("dev1", "good", many).getCode()).isEqualTo(ResponseCode.CHANGED);
        assertThat(written).hasSize(200);
        assertThat(post("dev1", "good", "\"" + "x".repeat(300_000) + "\"").getCode())
                .isEqualTo(ResponseCode.REQUEST_ENTITY_TOO_LARGE);
    }

    /** 总线写不进去：到时让设备重发，之后恢复也不再写这一条；名额要还回来。 */
    @Test
    void asksToRetryWhenTheDataCannotBeStored() throws Exception {
        start(1, Duration.ofMillis(300));
        busDown = true;
        CoapResponse r = post("dev1", "good", ONE);
        assertThat(r.getCode()).isEqualTo(ResponseCode.SERVICE_UNAVAILABLE);
        assertThat(r.getOptions().getMaxAge()).isEqualTo(5);
        busDown = false;
        Thread.sleep(200);
        assertThat(written).isEmpty();
        assertThat(post("dev1", "good", ONE).getCode()).isEqualTo(ResponseCode.CHANGED);
        assertThat(written).hasSize(1);
    }

    /** 超过 1 秒才写成功：先确认收到、再单独回结果；设备不重传，也就不会写两遍。 */
    @Test
    void slowStorageStillAnswersOnce() throws Exception {
        start(8, Duration.ofSeconds(8));
        busDelay = 2500;
        assertThat(post("dev1", "good", ONE).getCode()).isEqualTo(ResponseCode.CHANGED);
        assertThat(written).hasSize(1);
    }

    /**
     * 经 NAT 或转发上来时，不同设备会先后用到同一个来源端口，16 位的消息编号也可能碰巧相同：内容不同就是新的一条，
     * 不能当成重传、只回「成功」却不保存（2026-12-31 压测 15 万条里丢过 1 条）。真正的重传仍只写一次。
     */
    @Test
    void doesNotMistakeAnotherDeviceForARetransmission() throws Exception {
        start(8, Duration.ofSeconds(3));
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(3000);
            for (String key : List.of("dev1", "dev2", "dev2")) {
                Request request = Request.newPost();
                request.setURI("coap://127.0.0.1:" + port + "/device-data?key=" + key + "&secret=good");
                request.setMID(77);
                request.setToken(new byte[]{1, 2});
                request.setPayload(ONE);
                byte[] packet = new UdpDataSerializer().serializeRequest(request).getBytes();
                socket.send(new DatagramPacket(packet, packet.length, new InetSocketAddress("127.0.0.1", port)));
                byte[] reply = new byte[64];
                socket.receive(new DatagramPacket(reply, reply.length));
                assertThat(reply[1]).as(key).isEqualTo((byte) 0x44);
            }
        }
        assertThat(written).extracting(RawMessage::deviceKey).containsExactly("dev1", "dev2");
    }

    /** 没有说明页和资源清单：小请求换不来大回复。 */
    @Test
    void exposesNothingElse() throws Exception {
        start(8, Duration.ofSeconds(3));
        for (String path : List.of("", ".well-known/core")) {
            CoapClient c = new CoapClient("coap://127.0.0.1:" + port + "/" + path);
            CoapResponse r = c.get();
            c.shutdown();
            assertThat(r.isSuccess()).as(path).isFalse();
            assertThat(r.getPayload()).as(path).hasSizeLessThan(20);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"RSA", "EC"})
    void encryptsWithTheSameCertificateFilesAsTheOtherServices(String algorithm) throws Exception {
        writeCertificate(algorithm);
        start(8, Duration.ofSeconds(3));
        DtlsConnectorConfig config = CoapUplinkServer.algorithms(
                        DtlsConnectorConfig.builder(Configuration.createStandardWithoutFile()), "RSA".equals(algorithm))
                .setAddress(new InetSocketAddress(0)).set(DtlsConfig.DTLS_ROLE, DtlsRole.CLIENT_ONLY)
                .set(DtlsConfig.DTLS_VERIFY_SERVER_CERTIFICATES_SUBJECT, false)
                .setAdvancedCertificateVerifier(StaticNewAdvancedCertificateVerifier.builder().setTrustedCertificates(
                        SslContextUtil.loadCertificateChain(dir.resolve("tls.crt").toString(), null, null)).build())
                .build();
        CoapClient client = new CoapClient("coaps://127.0.0.1:" + tlsPort + "/device-data?key=dev1&secret=good");
        client.setEndpoint(CoapEndpoint.builder().setConnector(new DTLSConnector(config)).build());
        client.setTimeout(8000L);
        try {
            assertThat(client.post(ONE, 50).getCode()).isEqualTo(ResponseCode.CHANGED);
        } finally {
            client.shutdown();
        }
        assertThat(written).hasSize(1);
    }

    /** 证书坏了只是没有加密端口，不加密的照常收。 */
    @Test
    void aBrokenCertificateDoesNotStopTheRest() throws Exception {
        Files.writeString(dir.resolve("tls.crt"), "x");
        Files.writeString(dir.resolve("tls.key"), "x");
        start(8, Duration.ofSeconds(3));
        assertThat(post("dev1", "good", ONE).getCode()).isEqualTo(ResponseCode.CHANGED);
    }

    /** 用 JDK 的 keytool 现生成，仓库里不放私钥。 */
    private void writeCertificate(String algorithm) throws Exception {
        Path store = dir.resolve("s.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "a", "-keyalg", algorithm, "-dname", "CN=localhost", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", "changeit")
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertThat(p.waitFor()).isZero();
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            ks.load(in, "changeit".toCharArray());
        }
        pem("tls.crt", "CERTIFICATE", ks.getCertificate("a").getEncoded());
        pem("tls.key", "PRIVATE KEY", ks.getKey("a", "changeit".toCharArray()).getEncoded());
    }

    private void pem(String name, String type, byte[] der) throws Exception {
        Files.writeString(dir.resolve(name), "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der) + "\n-----END " + type + "-----\n");
    }
}
