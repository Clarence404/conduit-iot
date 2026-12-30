package dev.conduit.collector.poll;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 轮询同一个网络地址上的设备（V1.1-B）：一个线程、一条连接，依次读。很多设备和串口服务器只允许一个连接，
 * 试读因此也排进这里。读不到的设备放慢到至少 30 秒一次，免得每次都等到超时、拖慢同一条线上的其他设备。
 */
public final class EndpointPoller<C extends Connection> implements AutoCloseable {

    /** 读到结果时的回调，在轮询线程上调用。 */
    @FunctionalInterface
    public interface Listener {
        void onRead(PollTask<?> task, long at, ReadResult result);
    }

    private static final long OFFLINE_RETRY_MILLIS = 30_000;
    private static final Logger log = LoggerFactory.getLogger(EndpointPoller.class);

    private final C connection;
    private final List<Scheduled<C>> tasks;
    private final Listener listener;
    private final BlockingQueue<Consumer<C>> requests = new LinkedBlockingQueue<>();
    private final Thread thread;
    private volatile boolean stopped;

    /**
     * @param name       地址，用于线程名与日志
     * @param connection 到这个地址的连接，停止时由本类关闭
     */
    public EndpointPoller(String name, C connection, List<PollTask<C>> devices, Listener listener) {
        this.connection = connection;
        this.listener = listener;
        long now = System.currentTimeMillis();
        this.tasks = new ArrayList<>(devices.size());
        for (int i = 0; i < devices.size(); i++) {
            PollTask<C> d = devices.get(i);
            // 同一条线上的设备在一个周期内错开
            tasks.add(new Scheduled<>(d, now + d.intervalSeconds() * 1000L * i / devices.size()));
        }
        this.thread = Thread.ofVirtual().name("poll-" + name).unstarted(this::run);
    }

    public void start() {
        thread.start();
    }

    /** 插队执行一次试读，用同一条连接。 */
    public void submit(Consumer<C> request) {
        requests.add(request);
    }

    private void run() {
        while (!stopped) {
            try {
                Scheduled<C> due = null;
                for (Scheduled<C> t : tasks) {
                    if (due == null || t.nextAt < due.nextAt) {
                        due = t;
                    }
                }
                long wait = due == null ? 1000 : due.nextAt - System.currentTimeMillis();
                Consumer<C> request = requests.poll(Math.max(0, wait), TimeUnit.MILLISECONDS);
                if (request != null) {
                    request.accept(connection);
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
        connection.close();
    }

    private void poll(Scheduled<C> t) {
        long at = System.currentTimeMillis();
        long interval = t.task.intervalSeconds() * 1000L;
        t.failures++;
        // 先排好下一次：读取或回调抛异常时也不会原地死循环
        t.schedule(at, interval);
        ReadResult r = t.task.reader().apply(connection);
        if (stopped) {
            return;
        }
        if (r.error() == null) {
            t.failures = 0;
        } else if (t.failures >= DeviceStatus.OFFLINE_AFTER) {
            t.schedule(at, Math.max(interval, OFFLINE_RETRY_MILLIS));
        }
        listener.onRead(t.task, at, r);
    }

    @Override
    public void close() {
        stopped = true;
        // 不等它：线程可能正在等超时，最多几秒后自己退出，此后不再回调
        thread.interrupt();
        connection.close();
    }

    /** 一台设备的安排。 */
    private static final class Scheduled<C extends Connection> {
        final PollTask<C> task;
        long nextAt;
        int failures;

        Scheduled(PollTask<C> task, long nextAt) {
            this.task = task;
            this.nextAt = nextAt;
        }

        /** 按固定节奏排下一次；落后超过一个周期时跳过错过的，不连着补读。 */
        void schedule(long now, long interval) {
            long planned = Math.min(nextAt, now) + interval;
            nextAt = planned > now ? planned : now + interval;
        }
    }
}
