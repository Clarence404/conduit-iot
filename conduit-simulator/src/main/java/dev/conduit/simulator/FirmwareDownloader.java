package dev.conduit.simulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.function.IntConsumer;

/**
 * 模拟设备的固件下载（V0.4-C spec 4.2 设备侧）：{@code GET url}，请求头 {@code Authorization: Bearer <令牌>}，
 * 边读边按每满 25 % 回调一次进度；中途断开（异常或内容短于通知里的 size）时以已下载的字节数带
 * {@code Range: bytes=<已下载>-} 续传一次，服务端返回 200 时从头重收。下载完整后由调用方（或 {@link #download}）校验 SHA-256。
 * 不记录令牌与固件内容；整个文件放在内存里（模拟器只下演示包与测试包，最大 64 MiB）。
 */
public final class FirmwareDownloader {

    private static final Logger log = LoggerFactory.getLogger(FirmwareDownloader.class);
    private static final int BUFFER = 64 * 1024;

    private final HttpClient http;
    private final Duration requestTimeout;

    /** 连接超时 5 秒、单次请求最长 5 分钟。 */
    public FirmwareDownloader() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), Duration.ofMinutes(5));
    }

    FirmwareDownloader(HttpClient http, Duration requestTimeout) {
        this.http = http;
        this.requestTimeout = requestTimeout;
    }

    /**
     * 下载并校验。
     *
     * @param onPercent 每满 25 % 回调一次（25、50、75、100），续传不重复回调
     * @return 下载完整且 SHA-256（小写十六进制，不区分大小写比较）一致时为 true；下载失败、长度不符、校验不符为 false
     */
    public boolean download(URI url, String token, long size, String sha256, IntConsumer onPercent) {
        byte[] data = fetch(url, token, size, onPercent);
        return data != null && sha256 != null && sha256.equalsIgnoreCase(sha256Hex(data));
    }

    /**
     * 只下载、不校验。
     *
     * @return 恰好 size 字节的内容；下载失败（续传一次后仍失败）、长度不符或 size 不合法时为 null
     */
    public byte[] fetch(URI url, String token, long size, IntConsumer onPercent) {
        if (size < 1 || size > Integer.MAX_VALUE - 8) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(size, 1 << 20));
        Progress progress = new Progress(size, onPercent);
        try {
            get(url, token, size, out, progress);
        } catch (IOException first) {
            if (Thread.currentThread().isInterrupted()) {
                return null;
            }
            log.debug("Firmware download from {} broke after {} bytes, resuming once: {}", url, out.size(),
                    first.getMessage());
            try {
                get(url, token, size, out, progress);
            } catch (IOException second) {
                log.debug("Firmware download from {} failed again: {}", url, second.getMessage());
                return null;
            }
        }
        return out.size() == size ? out.toByteArray() : null;
    }

    /** 小写十六进制 SHA-256。 */
    public static String sha256Hex(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 一次 GET：out 里已有内容时带 Range 从其末尾续传（206 追加，200 清空重收）；读到的内容追加进 out。
     *
     * @throws IOException 状态码不是 200 / 206、连接异常、内容比 size 长或短
     */
    private void get(URI url, String token, long size, ByteArrayOutputStream out, Progress progress)
            throws IOException {
        long from = out.size();
        HttpRequest.Builder request = HttpRequest.newBuilder(url).timeout(requestTimeout).GET()
                .header("Authorization", "Bearer " + token);
        if (from > 0) {
            request.header("Range", "bytes=" + from + "-");
        }
        HttpResponse<InputStream> response;
        try {
            response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted");
        }
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status == 200 && from > 0) {
                out.reset();
            } else if (!(status == 200 || (status == 206 && from > 0))) {
                throw new IOException("HTTP " + status);
            }
            byte[] buffer = new byte[BUFFER];
            for (int n; (n = body.read(buffer)) >= 0; ) {
                out.write(buffer, 0, n);
                if (out.size() > size) {
                    throw new IOException("body longer than " + size + " bytes");
                }
                progress.update(out.size());
            }
        }
        if (out.size() < size) {
            throw new IOException("body ended at " + out.size() + " of " + size + " bytes");
        }
    }

    /** 按已下载字节数每满 25 % 回调一次，只前进不重复。 */
    private static final class Progress {
        private final long size;
        private final IntConsumer onPercent;
        private int next = 25;

        Progress(long size, IntConsumer onPercent) {
            this.size = size;
            this.onPercent = onPercent;
        }

        void update(long downloaded) {
            while (next <= 100 && downloaded * 100 >= next * size) {
                onPercent.accept(next);
                next += 25;
            }
        }
    }
}
