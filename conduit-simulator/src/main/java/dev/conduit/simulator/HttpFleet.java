package dev.conduit.simulator;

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
 * 用 HTTP 上报的演示设备（V1.1-A），也是 HTTP 上报的参考实现：每分钟采一次；发送成功（200）才删掉，
 * 没发出去的留着，下次合成一个数组一起发。按设备 Key 排序的最后一台模拟休眠的电池设备：每 20 分钟里有 10 分钟
 * 只采不发，醒来后一次补齐，用来演示「多久没上报算离线」与批量补传。
 */
public final class HttpFleet implements AutoCloseable {

    /** 演示产品（V40）。 */
    static final String PRODUCT = "环境监测仪（HTTP）";
    static final Duration INTERVAL = Duration.ofSeconds(60);
    /** 平台一次最多收 200 条。 */
    static final int MAX_ITEMS = 200;
    private static final long SLEEP_CYCLE_MILLIS = 20 * 60_000L;
    private static final long AWAKE_MILLIS = 10 * 60_000L;

    private static final Logger log = LoggerFactory.getLogger(HttpFleet.class);

    private final String url;
    private final int maxPending;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();
    private ScheduledExecutorService scheduler;

    /**
     * @param baseUrl    平台地址（协议 + 主机 + 端口）；空表示不模拟
     * @param maxPending 每台设备最多保留多少条没发出去的，满了丢最早的
     */
    public HttpFleet(String baseUrl, int maxPending) {
        this.url = baseUrl.isEmpty() ? "" : baseUrl + "/api/v1/device-data";
        this.maxPending = maxPending;
    }

    /** 开始上报，立即返回；各设备在一个周期内错开。 */
    public void start(List<SimulatedDevice> devices) {
        if (devices.isEmpty() || url.isEmpty()) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "http-fleet");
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
        log.info("Reporting {} devices of product '{}' over HTTP to {}; {} sleeps 10 of every 20 min",
                devices.size(), PRODUCT, url, sleeper);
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
            log.warn("HTTP report of {} failed, {} kept: {}", device.key(), device.pending.size(), e.toString());
        }
    }

    /** 休眠设备此刻是否醒着。 */
    static boolean awake(long now) {
        return Math.floorMod(now, SLEEP_CYCLE_MILLIS) < AWAKE_MILLIS;
    }

    private void flush(Device device) throws IOException, InterruptedException {
        while (!device.pending.isEmpty()) {
            List<byte[]> batch = device.pending.stream().limit(MAX_ITEMS).toList();
            int status = post(device, body(batch));
            if (status != 200 && status != 400) {
                log.warn("HTTP report of {} got {}, {} kept", device.key(), status, device.pending.size());
                return;
            }
            if (status == 400) {
                // 平台看不懂的内容重发也没有用
                log.warn("HTTP report of {} rejected, {} dropped", device.key(), batch.size());
            }
            batch.forEach(sent -> device.pending.removeFirst());
        }
    }

    /** 一条时为对象，多条时为数组。 */
    static String body(List<byte[]> items) {
        List<String> texts = items.stream().map(b -> new String(b, StandardCharsets.UTF_8)).toList();
        return texts.size() == 1 ? texts.getFirst() : "[" + String.join(",", texts) + "]";
    }

    private int post(Device device, String body) throws IOException, InterruptedException {
        String basic = Base64.getEncoder().encodeToString((device.key() + ":" + device.source.credentials()
                .secret()).getBytes(StandardCharsets.UTF_8));
        return http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Basic " + basic).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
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
}
