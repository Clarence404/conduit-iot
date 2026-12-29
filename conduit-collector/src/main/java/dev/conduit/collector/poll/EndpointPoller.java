package dev.conduit.collector.poll;

import dev.conduit.collector.config.CollectorConfig.Device;
import dev.conduit.collector.config.CollectorConfig.Framing;
import dev.conduit.collector.config.Point;
import dev.conduit.collector.modbus.ModbusClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 轮询同一个网络地址上的设备（V1.1-B）：一个线程、一条连接，依次读。很多设备和串口服务器只允许一个连接，
 * 试读因此也排进这里。读不到的设备放慢到至少 30 秒一次，免得每次都等到超时、拖慢同一条线上的其他设备。
 */
public final class EndpointPoller implements AutoCloseable {

    /** 网络地址。 */
    public record Endpoint(String host, int port, Framing framing) {
    }

    /** 读到结果时的回调，在轮询线程上调用。 */
    @FunctionalInterface
    public interface Listener {
        void onRead(Device device, long at, DeviceReader.Result result);
    }

    static final int TIMEOUT_MILLIS = 3000;
    private static final long OFFLINE_RETRY_MILLIS = 30_000;
    private static final Logger log = LoggerFactory.getLogger(EndpointPoller.class);

    private final ModbusClient client;
    private final Task[] tasks;
    private final Listener listener;
    private final BlockingQueue<Consumer<ModbusClient>> requests = new LinkedBlockingQueue<>();
    private final Thread thread;
    private volatile boolean stopped;

    /**
     * @param points 设备 → 它的点表
     */
    public EndpointPoller(Endpoint endpoint, List<Device> devices, java.util.function.Function<Device, List<Point>> points,
                          Listener listener) {
        this.client = new ModbusClient(endpoint.host(), endpoint.port(), endpoint.framing(), TIMEOUT_MILLIS);
        this.listener = listener;
        long now = System.currentTimeMillis();
        this.tasks = new Task[devices.size()];
        for (int i = 0; i < tasks.length; i++) {
            Device d = devices.get(i);
            // 同一条线上的设备在一个周期内错开
            tasks[i] = new Task(d, new DeviceReader(d.unitId(), points.apply(d)),
                    now + d.intervalSeconds() * 1000L * i / tasks.length);
        }
        this.thread = Thread.ofVirtual().name("poll-" + endpoint.host() + ":" + endpoint.port()).unstarted(this::run);
    }

    public void start() {
        thread.start();
    }

    /** 插队执行一次试读，用同一条连接。 */
    public void submit(Consumer<ModbusClient> request) {
        requests.add(request);
    }

    private void run() {
        while (!stopped) {
            try {
                Task due = null;
                for (Task t : tasks) {
                    if (due == null || t.nextAt < due.nextAt) {
                        due = t;
                    }
                }
                long wait = due == null ? 1000 : due.nextAt - System.currentTimeMillis();
                Consumer<ModbusClient> request = requests.poll(Math.max(0, wait), TimeUnit.MILLISECONDS);
                if (request != null) {
                    request.accept(client);
                } else if (due != null && !stopped) {
                    poll(due);
                }
            } catch (InterruptedException e) {
                break;
            } catch (RuntimeException e) {
                // 单次出错不能让这个地址上的设备从此没人读；停止时连接被别的线程关掉，出错是正常的
                if (!stopped) {
                    log.error("Polling {} failed", thread.getName(), e);
                }
            }
        }
        client.close();
    }

    private void poll(Task t) {
        long at = System.currentTimeMillis();
        long interval = t.device.intervalSeconds() * 1000L;
        t.failures++;
        // 先排好下一次：读取或回调抛异常时也不会原地死循环
        t.schedule(at, interval);
        DeviceReader.Result r = t.reader.read(client);
        if (stopped) {
            return;
        }
        if (r.error() == null) {
            t.failures = 0;
        } else if (t.failures >= DeviceStatus.OFFLINE_AFTER) {
            t.schedule(at, Math.max(interval, OFFLINE_RETRY_MILLIS));
        }
        listener.onRead(t.device, at, r);
    }

    @Override
    public void close() {
        stopped = true;
        // 不等它：线程可能正在等超时，最多几秒后自己退出，此后不再回调
        thread.interrupt();
        client.close();
    }

    /** 一台设备的安排。 */
    private static final class Task {
        final Device device;
        final DeviceReader reader;
        long nextAt;
        int failures;

        Task(Device device, DeviceReader reader, long nextAt) {
            this.device = device;
            this.reader = reader;
            this.nextAt = nextAt;
        }

        /** 按固定节奏排下一次；落后超过一个周期时跳过错过的，不连着补读。 */
        void schedule(long now, long interval) {
            long planned = Math.min(nextAt, now) + interval;
            nextAt = planned > now ? planned : now + interval;
        }
    }
}
