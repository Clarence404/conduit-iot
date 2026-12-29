package dev.conduit.server.overview;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 设备统计的共用快照（首页、产品列表、资产页、平台总览、租户列表）。逐台读在线状态的开销与设备数成正比，几万台时一次要几秒，不能每次打开页面都读一遍。
 *
 * <p>同一份数据只有第一次要等，同时到来的请求等同一次结果；之后一律直接给现成的，旧了就在后台重读。
 * 30 分钟内有人用过的每 30 秒重读，数字最多晚约一分钟；没人用的改为每 5 分钟重读，只保留最近用过的
 * {@value #KEEP_IDLE} 份，免得内存与读取量随大租户的数量无限增长。
 * 快照不分使用者，<b>按可见范围过滤由调用方做</b>。各 server 实例各有一份。
 */
@Component
public class Snapshots implements DisposableBean {

    static final long REFRESH_MILLIS = 30_000;
    /** 取用时比这更旧就在后台重读，本次仍给旧的，不让人等。 */
    static final long STALE_MILLIS = 90_000;
    /** 后台重读连续失败时，超过这么久的旧数据不再给出，改为当场读取。 */
    static final long MAX_AGE_MILLIS = 900_000;
    static final long IDLE_MILLIS = 1_800_000;
    static final long IDLE_REFRESH_MILLIS = 300_000;
    static final int KEEP_IDLE = 20;
    /** 读取超过这么久就记日志，提示首次打开会慢。 */
    private static final long SLOW_MILLIS = 1_000;
    private static final Logger log = LoggerFactory.getLogger(Snapshots.class);

    private final Clock clock;
    private final Map<Object, Entry> entries = new ConcurrentHashMap<>();
    /** 后台重读逐个进行，不同时压数据库与 Redis。 */
    private final ScheduledExecutorService refresher = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "home-refresh"));
    /** 首次读取用，避免一个大租户挡住其他人。 */
    private final ExecutorService loaders = Executors.newFixedThreadPool(4, r -> daemon(r, "home-load"));

    private static final class Entry {
        final Object key;
        final Supplier<?> loader;
        volatile Object value;
        volatile long loadedAt = Long.MIN_VALUE;
        volatile long usedAt;
        CompletableFuture<Object> loading;

        Entry(Object key, Supplier<?> loader) {
            this.key = key;
            this.loader = loader;
        }
    }

    public Snapshots(Clock clock) {
        this.clock = clock;
        refresher.scheduleWithFixedDelay(this::refresh, REFRESH_MILLIS, REFRESH_MILLIS, TimeUnit.MILLISECONDS);
    }

    /**
     * 取一份快照，没有时等待读取；旧了先给旧的，同时在后台重读。
     *
     * @param loader 读取方式；在单独的线程上执行，没有请求的租户与授权上下文，须自己设置
     */
    @SuppressWarnings("unchecked")
    public <T> T get(Object key, Supplier<T> loader) {
        Entry e = entries.computeIfAbsent(key, k -> new Entry(k, loader));
        long now = clock.millis();
        e.usedAt = now;
        if (e.loadedAt != Long.MIN_VALUE && now - e.loadedAt <= MAX_AGE_MILLIS) {
            if (now - e.loadedAt > STALE_MILLIS) {
                load(e);
            }
            return (T) e.value;
        }
        try {
            return (T) load(e).join();
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw ex;
        }
    }

    /** 提前读取，不等结果；已有可用的或正在读时什么也不做。失败不通知调用方，真正取用时会再读。 */
    public void warm(Object key, Supplier<?> loader) {
        Entry e = entries.computeIfAbsent(key, k -> new Entry(k, loader));
        long now = clock.millis();
        e.usedAt = now;
        if (e.loadedAt == Long.MIN_VALUE || now - e.loadedAt > STALE_MILLIS) {
            load(e);
        }
    }

    private CompletableFuture<Object> load(Entry e) {
        synchronized (e) {
            if (e.loading == null) {
                CompletableFuture<Object> f = CompletableFuture.supplyAsync(() -> read(e), loaders);
                e.loading = f;
                f.whenComplete((v, t) -> {
                    synchronized (e) {
                        e.loading = null;
                    }
                });
            }
            return e.loading == null ? CompletableFuture.completedFuture(e.value) : e.loading;
        }
    }

    private Object read(Entry e) {
        long at = clock.millis();
        Object value = e.loader.get();
        long elapsed = clock.millis() - at;
        if (elapsed >= SLOW_MILLIS) {
            log.info("Home snapshot is slow to load: key={} elapsedMs={}", e.key, elapsed);
        }
        e.value = value;
        e.loadedAt = at;
        return value;
    }

    /** 重读：有人用的每次都读，没人用的隔久些读；没人用的超出保留份数时丢掉最久没用的。 */
    void refresh() {
        long now = clock.millis();
        entries.values().stream().filter(e -> idle(e, now)).sorted(Comparator.comparingLong((Entry e) -> e.usedAt).reversed())
                .skip(KEEP_IDLE).toList().forEach(e -> entries.remove(e.key, e));
        for (Entry e : entries.values()) {
            synchronized (e) {
                // 首次读取还没完成时不再读一遍，否则两次同时读几万台，第一次打开更慢
                if (e.loading != null || e.loadedAt == Long.MIN_VALUE) {
                    continue;
                }
            }
            if (idle(e, now) && now - e.loadedAt < IDLE_REFRESH_MILLIS) {
                continue;
            }
            try {
                load(e).join();
            } catch (CompletionException ex) {
                log.warn("Home snapshot refresh failed, keeping the previous one: {}", String.valueOf(ex.getCause()));
            }
        }
    }

    private static boolean idle(Entry e, long now) {
        return now - e.usedAt > IDLE_MILLIS;
    }

    @Override
    public void destroy() {
        refresher.shutdownNow();
        loaders.shutdownNow();
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }
}
