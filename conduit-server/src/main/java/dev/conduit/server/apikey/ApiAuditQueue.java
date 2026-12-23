package dev.conduit.server.apikey;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 调用审计的有界内存队列（V0.7-A spec 第 8 节）：请求线程只放入、从不阻塞在数据库上；满了丢弃新记录并计
 * {@code conduit.api.audit.dropped}（WARN 每分钟一条）。由 {@link ApiAuditWriter} 取走批量写库。
 * 审计是尽力而为：进程崩溃时队列中的记录丢失。
 */
@Component
public class ApiAuditQueue {

    private static final Logger log = LoggerFactory.getLogger(ApiAuditQueue.class);

    private final ArrayBlockingQueue<ApiCallRecord> queue;
    private final Counter dropped;
    private final ThrottledWarn warn;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition signal = lock.newCondition();
    /** 是否要求写线程立即醒来（持有 lock 时读写）。 */
    private boolean woken;
    private final int batchSize;

    public ApiAuditQueue(ApiKeyProperties properties, MeterRegistry meters, Clock clock) {
        this.queue = new ArrayBlockingQueue<>(properties.audit().queueCapacity());
        this.batchSize = properties.audit().batchSize();
        this.dropped = Counter.builder("conduit.api.audit.dropped").description("丢弃的 API 调用记录条数")
                .register(meters);
        Gauge.builder("conduit.api.audit.queue", queue, ArrayBlockingQueue::size).description("待写入的 API 调用记录条数")
                .register(meters);
        this.warn = new ThrottledWarn(clock);
    }

    /**
     * 放入一条记录；攒满一批时唤醒写线程。
     *
     * @return 队列已满、记录被丢弃时为 false
     */
    public boolean offer(ApiCallRecord record) {
        if (!queue.offer(record)) {
            drop(1, "queue full");
            return false;
        }
        if (queue.size() >= batchSize) {
            lock.lock();
            try {
                signal.signalAll();
            } finally {
                lock.unlock();
            }
        }
        return true;
    }

    /** 按放入顺序取出至多 max 条。 */
    public List<ApiCallRecord> drain(int max) {
        List<ApiCallRecord> batch = new ArrayList<>(Math.min(max, queue.size()));
        queue.drainTo(batch, max);
        return batch;
    }

    /** 队列中的条数。 */
    public int size() {
        return queue.size();
    }

    /** 计入丢弃（队列满或写库最终失败），WARN 每分钟最多一条。 */
    void drop(int count, String reason) {
        dropped.increment(count);
        if (warn.tryAcquire("dropped")) {
            log.warn("API call audit records dropped: count={} reason={}", count, reason);
        }
    }

    /** 等到攒满一批、超时或被 {@link #wake()}。 */
    void awaitBatch(long nanos) throws InterruptedException {
        lock.lock();
        try {
            while (!woken && queue.size() < batchSize && nanos > 0) {
                nanos = signal.awaitNanos(nanos);
            }
            woken = false;
        } finally {
            lock.unlock();
        }
    }

    /** 立即唤醒写线程（停止时用）。 */
    void wake() {
        lock.lock();
        try {
            woken = true;
            signal.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
