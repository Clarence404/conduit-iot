package dev.conduit.simulator;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 测试用的固件下载服务（JDK 内置 HttpServer，只监听 127.0.0.1）：按平台下载接口的约定，令牌错 404、单段
 * {@code Range: bytes=a-} 返回 206 剩余部分、无 Range 返回 200 全文件；可让第一次请求只发一半就断开，用于续传测试。
 * 记录每次请求的 Range 头（没有记空串）。
 */
final class FirmwareServer implements AutoCloseable {

    static final String PATH = "/api/v1/ota/download/";

    private final HttpServer server;
    private final byte[] data;
    private final String token;
    private final AtomicBoolean truncateNext = new AtomicBoolean();
    final List<String> ranges = new CopyOnWriteArrayList<>();

    FirmwareServer(byte[] data, String token) throws IOException {
        this.data = data;
        this.token = token;
        this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext(PATH, this::handle);
        server.start();
    }

    /** 下一次不带 Range 的请求只发一半内容就断开连接。 */
    FirmwareServer truncateFirstResponse() {
        truncateNext.set(true);
        return this;
    }

    /** 某个升级 id 的下载地址。 */
    URI uri(String id) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + PATH + id);
    }

    /** 本服务的「协议 + 主机 + 端口」。 */
    String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String range = exchange.getRequestHeaders().getFirst("Range");
            ranges.add(range == null ? "" : range);
            if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            if (range != null && range.startsWith("bytes=") && range.endsWith("-")) {
                int from = Integer.parseInt(range.substring(6, range.length() - 1));
                exchange.getResponseHeaders().set("Content-Range",
                        "bytes " + from + "-" + (data.length - 1) + "/" + data.length);
                exchange.sendResponseHeaders(206, data.length - from);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(data, from, data.length - from);
                }
                return;
            }
            if (truncateNext.compareAndSet(true, false)) {
                // 分块编码只发一半就结束：客户端收到的内容比通知里的 size 短（等同下载中途断开）
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(data, 0, data.length / 2);
                }
                return;
            }
            exchange.sendResponseHeaders(200, data.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(data);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
