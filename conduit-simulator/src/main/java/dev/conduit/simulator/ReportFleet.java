package dev.conduit.simulator;

import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapResponse;
import org.eclipse.californium.core.coap.CoAP.ResponseCode;
import org.eclipse.californium.core.coap.MediaTypeRegistry;
import org.eclipse.californium.core.config.CoapConfig;
import org.eclipse.californium.core.network.CoapEndpoint;
import org.eclipse.californium.elements.config.Configuration;
import org.eclipse.californium.elements.exception.ConnectorException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 用 HTTP（V1.1-A）或 CoAP（V1.1-D）上报的演示设备，也是这两种上报的参考实现：每分钟采一次；平台回复成功才删掉，
 * 没发出去的留着，下次合成一个数组一起发。按设备 Key 排序的最后一台模拟休眠的电池设备：每 20 分钟里有 10 分钟
 * 只采不发，醒来后一次补齐，用来演示「多久没上报算离线」与批量补传。
 */
public final class ReportFleet implements AutoCloseable {

    /** 用 HTTP 的演示产品（V40）。 */
    static final String HTTP_PRODUCT = "环境监测仪（HTTP）";
    /** 用 CoAP 的演示产品（V46）。 */
    static final String COAP_PRODUCT = "土壤墒情仪（CoAP）";
    static final Duration INTERVAL = Duration.ofSeconds(60);
    /** 平台一次最多收 200 条。 */
    static final int MAX_ITEMS = 200;
    private static final long SLEEP_CYCLE_MILLIS = 20 * 60_000L;
    private static final long AWAKE_MILLIS = 10 * 60_000L;

    private static final Logger log = LoggerFactory.getLogger(ReportFleet.class);

    /** 发一次，返回平台的结论。 */
    @FunctionalInterface
    interface Sender {
        Outcome send(String deviceKey, String secret, String body) throws IOException, InterruptedException;
    }

    /** STORED 已保存、REJECTED 平台看不懂、RETRY 稍后原样重发。 */
    enum Outcome {
        STORED, REJECTED, RETRY
    }

    private final String protocol;
    private final Sender sender;
    private final int maxPending;
    private ScheduledExecutorService scheduler;

    /**
     * @param protocol   协议名称，日志用
     * @param sender     怎么发；null 表示不模拟
     * @param maxPending 每台设备最多保留多少条没发出去的，满了丢最早的
     */
    ReportFleet(String protocol, Sender sender, int maxPending) {
        this.protocol = protocol;
        this.sender = sender;
        this.maxPending = maxPending;
    }

    /** 用 HTTP 上报；baseUrl 为协议 + 主机 + 端口，空表示不模拟。 */
    public static ReportFleet http(String baseUrl, int maxPending) {
        return new ReportFleet("HTTP", baseUrl.isEmpty() ? null : new HttpSender(baseUrl), maxPending);
    }

    /** 用 CoAP 上报；baseUrl 如 {@code coap://主机:5683}，空表示不模拟。 */
    public static ReportFleet coap(String baseUrl, int maxPending) {
        return new ReportFleet("CoAP", baseUrl.isEmpty() ? null : new CoapSender(baseUrl), maxPending);
    }

    /** 开始上报，立即返回；各设备在一个周期内错开。 */
    public void start(List<SimulatedDevice> devices) {
        if (devices.isEmpty() || sender == null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, protocol.toLowerCase(java.util.Locale.ROOT) + "-fleet");
            t.setDaemon(true);
            return t;
        });
        String sleeper = devices.stream().map(d -> d.credentials().deviceKey()).max(String::compareTo).orElseThrow();
        long step = INTERVAL.toMillis() / devices.size();
        for (int i = 0; i < devices.size(); i++) {
            Device device = new Device(devices.get(i), devices.get(i).credentials().deviceKey().equals(sleeper));
            scheduler.scheduleAtFixedRate(() -> tick(device, System.currentTimeMillis()), i * step,
                    INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
        }
        log.info("Reporting {} devices over {}; {} sleeps 10 of every 20 min", devices.size(), protocol, sleeper);
    }

    /** 采一条，醒着时把攒下的一起发出去。异常只记日志，否则定时任务会就此停掉。 */
    void tick(Device device, long now) {
        try {
            if (device.pending.size() >= maxPending) {
                device.pending.removeFirst();
            }
            var readings = device.source.readings().next(now, INTERVAL.toSeconds());
            String id = UUID.randomUUID().toString();
            device.pending.addLast(device.source.format() == PayloadFormat.FLAT
                    ? PayloadFactory.flat(id, now, readings) : PayloadFactory.property(id, now, readings));
            if (!device.sleeper || awake(now)) {
                flush(device);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            log.warn("{} report of {} failed, {} kept: {}", protocol, device.key(), device.pending.size(), e.toString());
        }
    }

    /** 休眠设备此刻是否醒着。 */
    static boolean awake(long now) {
        return Math.floorMod(now, SLEEP_CYCLE_MILLIS) < AWAKE_MILLIS;
    }

    private void flush(Device device) throws IOException, InterruptedException {
        while (!device.pending.isEmpty()) {
            List<byte[]> batch = device.pending.stream().limit(MAX_ITEMS).toList();
            Outcome outcome = sender.send(device.key(), device.source.credentials().secret(), body(batch));
            if (outcome == Outcome.RETRY) {
                log.warn("{} report of {} not accepted, {} kept", protocol, device.key(), device.pending.size());
                return;
            }
            if (outcome == Outcome.REJECTED) {
                // 平台看不懂的内容重发也没有用
                log.warn("{} report of {} rejected, {} dropped", protocol, device.key(), batch.size());
            }
            batch.forEach(sent -> device.pending.removeFirst());
        }
    }

    /** 一条时为对象，多条时为数组。 */
    static String body(List<byte[]> items) {
        List<String> texts = items.stream().map(b -> new String(b, StandardCharsets.UTF_8)).toList();
        return texts.size() == 1 ? texts.getFirst() : "[" + String.join(",", texts) + "]";
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** 一台设备与它还没发出去的数据。只在调度线程上使用。 */
    static final class Device {
        final SimulatedDevice source;
        final boolean sleeper;
        final Deque<byte[]> pending = new ArrayDeque<>();

        Device(SimulatedDevice source, boolean sleeper) {
            this.source = source;
            this.sleeper = sleeper;
        }

        String key() {
            return source.credentials().deviceKey();
        }
    }

    /** HTTP：200 已保存，400 内容不能用，其他稍后重发。 */
    private static final class HttpSender implements Sender {
        private final URI url;
        private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        HttpSender(String baseUrl) {
            this.url = URI.create(baseUrl + "/api/v1/device-data");
        }

        @Override
        public Outcome send(String deviceKey, String secret, String body) throws IOException, InterruptedException {
            String basic = Base64.getEncoder().encodeToString((deviceKey + ":" + secret).getBytes(StandardCharsets.UTF_8));
            int status = http.send(HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Basic " + basic).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding())
                    .statusCode();
            return status == 200 ? Outcome.STORED : status == 400 ? Outcome.REJECTED : Outcome.RETRY;
        }
    }

    /** CoAP：2.04 已保存，4.00 内容不能用，其他稍后重发。丢包重传与分块由库处理。 */
    private static final class CoapSender implements Sender {
        static {
            // 不先登记，库会去工作目录找配置文件并报错
            CoapConfig.register();
        }

        private final String url;
        private final CoapEndpoint endpoint = CoapEndpoint.builder()
                .setConfiguration(Configuration.createStandardWithoutFile()).build();

        CoapSender(String baseUrl) {
            this.url = baseUrl + "/device-data";
        }

        @Override
        public Outcome send(String deviceKey, String secret, String body) throws IOException {
            CoapClient client = new CoapClient(url + "?key=" + deviceKey + "&secret=" + secret);
            client.setEndpoint(endpoint);
            client.setTimeout(20_000L);
            try {
                CoapResponse response = client.post(body, MediaTypeRegistry.APPLICATION_JSON);
                if (response == null) {
                    throw new IOException("no answer");
                }
                return response.getCode() == ResponseCode.CHANGED ? Outcome.STORED
                        : response.getCode() == ResponseCode.BAD_REQUEST ? Outcome.REJECTED : Outcome.RETRY;
            } catch (ConnectorException e) {
                throw new IOException(e);
            } finally {
                client.shutdown();
            }
        }
    }
}
