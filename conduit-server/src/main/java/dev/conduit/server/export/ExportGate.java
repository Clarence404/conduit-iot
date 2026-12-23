package dev.conduit.server.export;

import dev.conduit.server.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 本实例的导出并发闸门（V0.6-B spec 4.1）：信号量容量为 {@code conduit.export.max-concurrent}（缺省 4）。导出同步占用 Tomcat 线程、
 * 逐批查询数据库，限制并发避免几次大导出拖垮查询与线程池。不排队：满了立即 429 {@code EXPORT_BUSY}，由界面提示稍后重试。
 * 只在本实例内计数，多实例部署时总并发为「实例数 × 上限」。
 */
@Component
public class ExportGate {

    private final Semaphore permits;

    public ExportGate(ExportProperties properties) {
        this.permits = new Semaphore(properties.maxConcurrent());
    }

    /**
     * 取一个导出名额；用完须关闭（try-with-resources），重复关闭只释放一次。
     *
     * @throws ApiException 429 {@code EXPORT_BUSY}：名额已满
     */
    public Permit acquire() {
        if (!permits.tryAcquire()) {
            throw ApiException.legacy(HttpStatus.TOO_MANY_REQUESTS, "导出任务较多，请稍后重试", "EXPORT_BUSY");
        }
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                permits.release();
            }
        };
    }

    /** 一个导出名额；{@link #close} 不抛受检异常。 */
    public interface Permit extends AutoCloseable {
        @Override
        void close();
    }
}
