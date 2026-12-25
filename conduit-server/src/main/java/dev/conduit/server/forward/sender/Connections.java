package dev.conduit.server.forward.sender;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 每个转发一条长连接，配置版本变了就换新的，闲置后关闭。同一转发的并发发送共用一条。
 * 只在平台线程上使用。
 *
 * @param <T> 连接类型
 */
final class Connections<T> {

    private static final class Entry<T> {
        private final T value;
        private final int version;
        private int inUse;
        private boolean stale;
        private long lastUsed = System.nanoTime();

        private Entry(T value, int version) {
            this.value = value;
            this.version = version;
        }
    }

    private final Map<Long, Entry<T>> entries = new HashMap<>();
    private final Map<Long, Object> locks = new ConcurrentHashMap<>();
    private final Consumer<T> closer;

    Connections(Consumer<T> closer) {
        this.closer = closer;
    }

    /**
     * 借出一条连接，用完须 {@link Lease#close}；发送失败时先 {@link Lease#discard}，下次重新建立。
     * 创建可能要解析域名，只锁住这一个转发，不挡别的。
     */
    Lease acquire(long id, int version, Supplier<T> factory) {
        synchronized (locks.computeIfAbsent(id, k -> new Object())) {
            Entry<T> old;
            synchronized (this) {
                old = entries.get(id);
                if (old != null && old.version == version) {
                    old.inUse++;
                    return new Lease(id, old);
                }
            }
            if (old != null) {
                retire(id, old);
            }
            Entry<T> fresh = new Entry<>(factory.get(), version);
            fresh.inUse++;
            synchronized (this) {
                entries.put(id, fresh);
            }
            return new Lease(id, fresh);
        }
    }

    final class Lease implements AutoCloseable {
        private final long id;
        private final Entry<T> entry;

        private Lease(long id, Entry<T> entry) {
            this.id = id;
            this.entry = entry;
        }

        T get() {
            return entry.value;
        }

        void discard() {
            retire(id, entry);
        }

        @Override
        public void close() {
            boolean last;
            synchronized (Connections.this) {
                entry.inUse--;
                entry.lastUsed = System.nanoTime();
                last = entry.stale && entry.inUse == 0;
            }
            if (last) {
                closer.accept(entry.value);
            }
        }
    }

    /** 不再借出；没人在用时立即关闭，否则由最后一个使用者关闭。 */
    private void retire(long id, Entry<T> e) {
        boolean idle;
        synchronized (this) {
            entries.remove(id, e);
            idle = !e.stale && e.inUse == 0;
            e.stale = true;
        }
        if (idle) {
            closer.accept(e.value);
        }
    }

    void close(long id) {
        Entry<T> e;
        synchronized (this) {
            e = entries.get(id);
        }
        if (e != null) {
            retire(id, e);
        }
    }

    void closeIdle(Duration idle) {
        List<Map.Entry<Long, Entry<T>>> old = new ArrayList<>();
        synchronized (this) {
            long now = System.nanoTime();
            entries.entrySet().stream().filter(x -> x.getValue().inUse == 0 && now - x.getValue().lastUsed > idle.toNanos())
                    .forEach(x -> old.add(Map.entry(x.getKey(), x.getValue())));
        }
        old.forEach(x -> retire(x.getKey(), x.getValue()));
    }

    synchronized int size() {
        return entries.size();
    }
}
