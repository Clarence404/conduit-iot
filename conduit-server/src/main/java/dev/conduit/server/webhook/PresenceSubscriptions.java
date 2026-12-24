package dev.conduit.server.webhook;

import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.WebhookDispatchMapper;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 哪些租户有勾选「设备上下线」的启用推送。规则运行时每条消息都要问，因此缓存 5 秒；新建或停用推送约 5 秒后生效。
 * 用 ReentrantLock 而不是 synchronized：规则流是虚拟线程，JDK 21 上持监视器查库会钉住载体线程；刷新期间其他线程先用旧结果。
 * 读库失败且从未读成功时抛出（运行时从存档重放，不会漏），读成功过则沿用上次结果。
 */
@Component
public class PresenceSubscriptions {

    private static final long TTL_NANOS = Duration.ofSeconds(5).toNanos();

    private record Snapshot(Set<Long> tenants, long loadedAt) {
    }

    private final WebhookDispatchMapper mapper;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile Snapshot snapshot;

    public PresenceSubscriptions(WebhookDispatchMapper mapper) {
        this.mapper = mapper;
    }

    /** 该租户是否需要上下线事件。 */
    public boolean wants(long tenantId) {
        Snapshot s = snapshot;
        if (s == null || System.nanoTime() - s.loadedAt() > TTL_NANOS) {
            s = reload(s);
        }
        return s.tenants().contains(tenantId);
    }

    private Snapshot reload(Snapshot seen) {
        if (seen == null) {
            lock.lock();
        } else if (!lock.tryLock()) {
            return seen;
        }
        try {
            if (snapshot != seen) {
                return snapshot; // 别的线程刚刷新过
            }
            snapshot = new Snapshot(Set.copyOf(TenantContext.callAsSystemQuietly(WebhookDispatcher.PURPOSE,
                    mapper::presenceTenants)), System.nanoTime());
        } catch (RuntimeException e) {
            if (seen == null) {
                throw e;
            }
            snapshot = new Snapshot(seen.tenants(), System.nanoTime());
        } finally {
            lock.unlock();
        }
        return snapshot;
    }
}
