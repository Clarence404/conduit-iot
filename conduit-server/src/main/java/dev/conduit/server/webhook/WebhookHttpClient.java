package dev.conduit.server.webhook;

import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 推送用的 HTTP 客户端（V0.7-B spec 第 6 节）。地址检查放在连接时的域名解析这一步：解析出的地址只要有一个不允许就整体拒绝，
 * 并且只连检查过的这一组地址，域名先指公网、随后改指内网也绕不过去。
 * <p>不跟随重定向、不走系统代理、不自动重试、不复用连接、不读响应正文；总时长到点即中断（分段拖延的响应也拖不住）。
 */
@Component
public class WebhookHttpClient {

    /** 失败类别：只给类别不给细节，避免被用来探测内网。 */
    public static final String BLOCKED_ADDRESS = "BLOCKED_ADDRESS";
    public static final String DNS_FAILED = "DNS_FAILED";
    public static final String CONNECT_FAILED = "CONNECT_FAILED";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String TLS_FAILED = "TLS_FAILED";
    public static final String HTTP_STATUS = "HTTP_STATUS";

    /**
     * 一次请求的结果。
     *
     * @param httpStatus 收到响应时的状态码，否则 null
     * @param error      失败类别，成功（2xx）为 null
     */
    public record Result(Integer httpStatus, String error, int durationMs) {
        public boolean ok() {
            return error == null;
        }
    }

    /** 解析出的地址不允许推送。 */
    public static final class BlockedAddressException extends UnknownHostException {
        BlockedAddressException() {
            super("blocked address");
        }
    }

    private static final int MAX_ADDRESSES = 3;

    private final WebhookProperties props;
    /** https：公网与放行的内网；http：只有放行的内网。 */
    private final CloseableHttpClient https;
    private final CloseableHttpClient http;
    private final NetworkRules rules;
    private final ScheduledExecutorService deadline = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "webhook-deadline");
        t.setDaemon(true);
        return t;
    });

    public WebhookHttpClient(NetworkRules rules, WebhookProperties props) {
        this.rules = rules;
        this.props = props;
        this.https = client(false);
        this.http = client(true);
    }

    private CloseableHttpClient client(boolean allowedOnly) {
        DnsResolver resolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                return resolvePermitted(host, allowedOnly);
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
        return HttpClients.custom()
                .setConnectionManager(PoolingHttpClientConnectionManagerBuilder.create().setDnsResolver(resolver)
                        .setMaxConnTotal(256).setMaxConnPerRoute(64)
                        .setDefaultConnectionConfig(ConnectionConfig.custom()
                                .setConnectTimeout(Timeout.of(props.connectTimeout()))
                                .setSocketTimeout(Timeout.of(props.requestTimeout())).build()).build())
                .setDefaultRequestConfig(RequestConfig.custom().setRedirectsEnabled(false)
                        .setConnectionRequestTimeout(Timeout.of(props.requestTimeout()))
                        .setResponseTimeout(Timeout.of(props.requestTimeout())).build())
                .setConnectionReuseStrategy((request, response, context) -> false)
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement().disableAuthCaching()
                .disableContentCompression().setUserAgent("Conduit-IoT-Webhook/1").build();
    }

    /** 域名解析（测试替换）。 */
    InetAddress[] lookup(String host) throws UnknownHostException {
        return InetAddress.getAllByName(host);
    }

    /**
     * 解析并检查一个主机，所有出站方式（HTTP、Kafka、MQTT）共用；调用方只能连返回的这些地址。
     *
     * @param allowedOnly true：不加密的连接，只允许部署放行的内网
     * @throws BlockedAddressException 有任何一个地址不允许
     */
    public InetAddress[] resolvePermitted(String host, boolean allowedOnly) throws UnknownHostException {
        InetAddress[] all = lookup(host);
        requirePermitted(all, allowedOnly);
        // 逐个尝试连接，限制个数，否则解析出很多不通的地址时总时长会超过认领租约
        return all.length <= MAX_ADDRESSES ? all : java.util.Arrays.copyOf(all, MAX_ADDRESSES);
    }

    private void requirePermitted(InetAddress[] all, boolean allowedOnly) throws BlockedAddressException {
        for (InetAddress a : all) {
            NetworkRules.Verdict v = rules.check(a);
            if (v == NetworkRules.Verdict.BLOCKED || (allowedOnly && v != NetworkRules.Verdict.ALLOWED)) {
                throw new BlockedAddressException();
            }
        }
    }

    /**
     * 保存地址时的预检，便于当场提示；真正的保证在连接时。
     *
     * @return null 可用；{@link #DNS_FAILED} 或 {@link #BLOCKED_ADDRESS}
     */
    public String precheck(URI uri) {
        try {
            requirePermitted(lookup(host(uri)), "http".equalsIgnoreCase(uri.getScheme()));
            return null;
        } catch (BlockedAddressException e) {
            return BLOCKED_ADDRESS;
        } catch (UnknownHostException e) {
            return DNS_FAILED;
        }
    }

    /** IPv6 字面地址去掉方括号。 */
    private static String host(URI uri) {
        String h = uri.getHost();
        return h.startsWith("[") ? h.substring(1, h.length() - 1) : h;
    }

    /** 以 POST 发送 JSON 正文；从不抛异常。 */
    public Result post(URI uri, Map<String, String> headers, String body) {
        long started = System.nanoTime();
        HttpPost request = new HttpPost(uri);
        headers.forEach(request::setHeader);
        request.setEntity(new ByteArrayEntity(body.getBytes(StandardCharsets.UTF_8), ContentType.APPLICATION_JSON));
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledFuture<?> timer = deadline.schedule(() -> {
            expired.set(true);
            request.cancel();
        }, props.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        Result result = null;
        try (ClassicHttpResponse response = ("https".equalsIgnoreCase(uri.getScheme()) ? https : http)
                .executeOpen(new HttpHost(uri.getScheme(), host(uri), uri.getPort()), request, null)) {
            int status = response.getCode();
            result = new Result(status, status >= 200 && status < 300 ? null : HTTP_STATUS, elapsed(started));
            // 不读正文：直接中断连接，不等对方把正文发完
            request.cancel();
            return result;
        } catch (IOException | RuntimeException e) {
            // 已拿到状态码后，中断与关闭连接时的异常不影响结果
            return result != null ? result : new Result(null, expired.get() ? TIMEOUT : classify(e), elapsed(started));
        } finally {
            timer.cancel(false);
        }
    }

    private static int elapsed(long started) {
        return (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
    }

    /** 沿异常链判断失败类别。 */
    public static String classify(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof BlockedAddressException) {
                return BLOCKED_ADDRESS;
            }
            if (t instanceof UnknownHostException) {
                return DNS_FAILED;
            }
            if (t instanceof SSLException) {
                return TLS_FAILED;
            }
            if (t instanceof java.net.SocketTimeoutException) {
                return TIMEOUT;
            }
        }
        return CONNECT_FAILED;
    }

    @PreDestroy
    void close() throws IOException {
        deadline.shutdownNow();
        https.close();
        http.close();
    }
}
