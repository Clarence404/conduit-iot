package dev.conduit.server.webhook;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 推送客户端：请求内容、失败类别、总时长、不跟随重定向，以及连接时的地址检查（预检之后域名改指内网也连不上）。
 * 本机地址永远禁止，因此用一个把本机当作「放行内网」的规则子类连接测试服务器。
 */
class WebhookHttpClientTest {

    private HttpServer server;
    private final List<String> received = new CopyOnWriteArrayList<>();
    private final AtomicInteger hits = new AtomicInteger();

    /** 本机视为放行的内网，其他照常。 */
    private static NetworkRules localAllowed() {
        return new NetworkRules(NetworkRulesTest.props()) {
            @Override
            public Verdict check(InetAddress a) {
                return a.isLoopbackAddress() ? Verdict.ALLOWED : super.check(a);
            }
        };
    }

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/ok", x -> {
            received.add(x.getRequestHeaders().getFirst("X-Conduit-Event") + "|" + x.getRequestHeaders().getFirst("Content-Type")
                    + "|" + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            x.sendResponseHeaders(204, -1);
            x.close();
        });
        server.createContext("/redirect", x -> {
            x.getResponseHeaders().add("Location", "/ok");
            x.sendResponseHeaders(302, -1);
            x.close();
        });
        server.createContext("/error", x -> {
            x.sendResponseHeaders(503, -1);
            x.close();
        });
        // 先给响应头再慢慢滴正文：不读正文，立即算成功
        server.createContext("/drip", x -> {
            x.sendResponseHeaders(200, 0);
            try (var out = x.getResponseBody()) {
                for (int i = 0; i < 100; i++) {
                    out.write('x');
                    out.flush();
                    Thread.sleep(100);
                }
            } catch (Exception ignored) {
                // 客户端已断开
            }
        });
        server.createContext("/slow", x -> {
            hits.incrementAndGet();
            try {
                Thread.sleep(6000);
            } catch (InterruptedException ignored) {
                // 测试结束
            }
            x.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void deliversAndClassifies() throws Exception {
        WebhookHttpClient client = new WebhookHttpClient(localAllowed(), NetworkRulesTest.props());
        assertThat(client.precheck(uri("/ok"))).isNull();
        WebhookHttpClient.Result ok = client.post(uri("/ok"), Map.of("X-Conduit-Event", "test"), "{\"a\":\"告警\"}");
        assertThat(ok.ok()).isTrue();
        assertThat(ok.httpStatus()).isEqualTo(204);
        assertThat(received).containsExactly("test|application/json; charset=UTF-8|{\"a\":\"告警\"}");

        WebhookHttpClient.Result redirect = client.post(uri("/redirect"), Map.of(), "{}");
        assertThat(redirect.error()).isEqualTo(WebhookHttpClient.HTTP_STATUS);
        assertThat(redirect.httpStatus()).isEqualTo(302);
        assertThat(received).as("不跟随重定向").hasSize(1);
        assertThat(client.post(uri("/error"), Map.of(), "{}").httpStatus()).isEqualTo(503);

        long t = System.nanoTime();
        assertThat(client.post(uri("/drip"), Map.of(), "{}").ok()).isTrue();
        assertThat(System.nanoTime() - t).isLessThan(1_500_000_000L);

        WebhookHttpClient.Result slow = client.post(uri("/slow"), Map.of(), "{}");
        assertThat(slow.error()).isEqualTo(WebhookHttpClient.TIMEOUT);
        assertThat(slow.durationMs()).isBetween(1500, 4000);
        assertThat(hits).as("不自动重试").hasValue(1);

        // 对方不会 TLS：直接回明文
        try (ServerSocket plain = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.startVirtualThread(() -> {
                try (var socket = plain.accept()) {
                    socket.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    socket.getInputStream().readNBytes(16);
                } catch (Exception ignored) {
                    // 客户端已断开
                }
            });
            assertThat(client.post(URI.create("https://127.0.0.1:" + plain.getLocalPort() + "/"), Map.of(), "{}").error())
                    .isEqualTo(WebhookHttpClient.TLS_FAILED);
        }
        int closed = freePort();
        assertThat(client.post(URI.create("http://127.0.0.1:" + closed + "/"), Map.of(), "{}").error())
                .isEqualTo(WebhookHttpClient.CONNECT_FAILED);
        client.close();
    }

    @Test
    void localAddressBlockedEvenAsLiteral() throws Exception {
        WebhookHttpClient client = new WebhookHttpClient(new NetworkRules(NetworkRulesTest.props("127.0.0.0/8")),
                NetworkRulesTest.props());
        assertThat(client.precheck(uri("/ok"))).isEqualTo(WebhookHttpClient.BLOCKED_ADDRESS);
        assertThat(client.post(uri("/ok"), Map.of(), "{}").error()).isEqualTo(WebhookHttpClient.BLOCKED_ADDRESS);
        assertThat(received).isEmpty();
        client.close();
    }

    /** 预检时域名指向公网，连接时改指内网：拒绝，且一个字节都没发出去。解析出多个地址时有一个不允许就整体拒绝。 */
    @Test
    void rebindingBlockedAtConnect() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        InetAddress open = InetAddress.getByAddress("evil.test", new byte[]{8, 8, 8, 8});
        InetAddress local = InetAddress.getByAddress("evil.test", new byte[]{127, 0, 0, 1});
        WebhookHttpClient client = new WebhookHttpClient(new NetworkRules(NetworkRulesTest.props()), NetworkRulesTest.props()) {
            @Override
            InetAddress[] lookup(String host) {
                return lookups.getAndIncrement() == 0 ? new InetAddress[]{open} : new InetAddress[]{open, local};
            }
        };
        URI evil = URI.create("https://evil.test:" + server.getAddress().getPort() + "/ok");
        assertThat(client.precheck(evil)).isNull();
        assertThat(client.post(evil, Map.of(), "{}").error()).isEqualTo(WebhookHttpClient.BLOCKED_ADDRESS);
        assertThat(lookups).hasValue(2);
        client.close();
    }

    /** 公网地址不能用 http；解析失败单独一类。 */
    @Test
    void plainHttpOnlyForAllowedNetworks() throws Exception {
        WebhookHttpClient client = new WebhookHttpClient(new NetworkRules(NetworkRulesTest.props()), NetworkRulesTest.props()) {
            @Override
            InetAddress[] lookup(String host) throws UnknownHostException {
                if (host.equals("missing.test")) {
                    throw new UnknownHostException(host);
                }
                return new InetAddress[]{InetAddress.getByAddress(host, new byte[]{8, 8, 8, 8})};
            }
        };
        assertThat(client.precheck(URI.create("http://public.test/"))).isEqualTo(WebhookHttpClient.BLOCKED_ADDRESS);
        assertThat(client.post(URI.create("http://public.test/"), Map.of(), "{}").error())
                .isEqualTo(WebhookHttpClient.BLOCKED_ADDRESS);
        assertThat(client.post(URI.create("https://missing.test/"), Map.of(), "{}").error())
                .isEqualTo(WebhookHttpClient.DNS_FAILED);
        client.close();
    }
}
