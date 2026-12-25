package dev.conduit.server.forward;

import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ForwardDispatchMapper;
import dev.conduit.server.tenant.system.ForwardDispatchMapper.FilterRow;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * 启用的转发要哪些数据。规则运行时每条数据都要问，因此缓存 5 秒；新建、修改或停用约 5 秒后生效。
 * 用 ReentrantLock 而不是 synchronized：规则流是虚拟线程，持监视器查库会钉住载体线程；刷新期间其他线程先用旧结果。
 * 从未读成功时抛出（运行时从存档重放，不会漏），读成功过则沿用上次结果。
 */
@Component
public class ForwardFilters {

    private static final long TTL_NANOS = Duration.ofSeconds(5).toNanos();

    /**
     * 一个转发的筛选条件。
     *
     * @param productKey 空 = 全部产品
     * @param properties 空集 = 全部测点
     */
    public record Filter(long id, long tenantId, String productKey, Set<String> properties, Long projectId, Long siteId) {
    }

    private record Snapshot(Map<Long, List<Filter>> byTenant, long loadedAt) {
    }

    private final ForwardDispatchMapper mapper;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile Snapshot snapshot;

    public ForwardFilters(ForwardDispatchMapper mapper) {
        this.mapper = mapper;
    }

    /** 该租户启用的转发；没有为空表。 */
    public List<Filter> of(long tenantId) {
        Snapshot s = snapshot;
        if (s == null || System.nanoTime() - s.loadedAt() > TTL_NANOS) {
            s = reload(s);
        }
        return s.byTenant().getOrDefault(tenantId, List.of());
    }

    /** 下次使用时重新读取（测试用）。 */
    void expire() {
        snapshot = null;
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
            List<FilterRow> rows = TenantContext.callAsSystemQuietly(ForwardDispatcher.PURPOSE, mapper::filters);
            Snapshot fresh = new Snapshot(rows.stream().map(ForwardFilters::filter)
                    .collect(Collectors.groupingBy(Filter::tenantId)), System.nanoTime());
            snapshot = fresh;
            return fresh;
        } catch (RuntimeException e) {
            if (seen == null) {
                throw e;
            }
            Snapshot kept = new Snapshot(seen.byTenant(), System.nanoTime());
            snapshot = kept;
            return kept;
        } finally {
            lock.unlock();
        }
    }

    private static Filter filter(FilterRow r) {
        return new Filter(r.getId(), r.getTenantId(), r.getProductKey(),
                r.getProperties() == null ? Set.of() : Set.copyOf(r.getProperties()), r.getScopeProjectId(), r.getScopeSiteId());
    }
}
