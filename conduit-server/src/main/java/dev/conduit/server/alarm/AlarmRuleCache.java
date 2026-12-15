package dev.conduit.server.alarm;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import dev.conduit.server.product.Product;
import dev.conduit.server.product.ProductMapper;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.AlarmRuleCacheMapper;
import dev.conduit.server.tenant.system.AlarmRuleCacheMapper.TenantStamp;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 每个 server 一个的规则缓存（V0.5-B spec 6.2）：启动时全量加载，之后每 {@code conduit.alarm.rule-poll}（默认 5 秒）
 * 经 {@link AlarmRuleCacheMapper}（{@code callAsSystemQuietly("alarm-rule-cache")}）查各租户的规则变更戳
 * （条数、版本和、最大更新时间），有变化的租户以该租户身份整体重载。规则修改到各实例生效最长约两个轮询周期。
 * 自带一个守护线程（SmartLifecycle），不启用全局 {@code @EnableScheduling}。
 *
 * <p><b>失败语义</b>：从未成功加载过时 {@link #applicable} 抛可恢复的基础设施异常（规则运行时据此从存档重放，
 * 而不是把「没加载」当成「没有规则」丢掉状态）；加载过之后某次轮询失败只记 WARN、沿用旧内容。
 * 物模型的读库错误同样原样抛出。
 */
@Component
public class AlarmRuleCache implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(AlarmRuleCache.class);
    /** 跨租户系统模式的用途标识。 */
    static final String PURPOSE = "alarm-rule-cache";

    /** 一个租户的规则：按 id 与按产品标识索引，附加载时的变更戳。 */
    private record TenantRules(TenantStamp stamp, Map<Long, AlarmRule> byId, Map<String, List<AlarmRule>> byProduct) {
    }

    private final AlarmRuleCacheMapper stamps;
    private final AlarmRuleMapper rules;
    private final ProductMapper products;
    private final ThingModelCache thingModels;
    private final AlarmProperties props;
    /**
     * 一次发布的完整快照：按租户的索引，加全部租户的规则按 id 索引（规则 id 全局唯一，供只拿到实例键的
     * {@code configVersion} 使用）。两者放进同一个不可变对象、由单个 volatile 引用发布，读者不会看到新旧混合。
     */
    private record Snapshot(Map<Long, TenantRules> tenants, Map<Long, AlarmRule> allById) {
    }

    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of());
    private volatile boolean loaded;
    private ScheduledExecutorService timer;

    public AlarmRuleCache(AlarmRuleCacheMapper stamps, AlarmRuleMapper rules, ProductMapper products,
                          ThingModelCache thingModels, AlarmProperties props) {
        this.stamps = stamps;
        this.rules = rules;
        this.products = products;
        this.thingModels = thingModels;
        this.props = props;
    }

    /**
     * 某设备适用的规则：指定类型、启用、范围覆盖该设备、且规则引用的属性仍在产品物模型中。
     *
     * @throws DataAccessResourceFailureException 缓存尚未成功加载过
     * @throws RuntimeException                   读物模型失败时原样抛出
     */
    public List<AlarmRule> applicable(long tenantId, String productKey, DeviceScope scope, RuleType type) {
        requireLoaded();
        TenantRules t = snapshot.tenants().get(tenantId);
        if (t == null) {
            return List.of();
        }
        List<AlarmRule> candidates = t.byProduct().getOrDefault(productKey, List.of());
        List<AlarmRule> out = new ArrayList<>();
        ProductProfile profile = null;
        boolean profileLoaded = false;
        for (AlarmRule r : candidates) {
            if (r.type() != type || !r.enabled() || !r.covers(scope)) {
                continue;
            }
            if (r.params().property() != null) {
                if (!profileLoaded) {
                    profile = thingModels.find(productKey).orElse(null);
                    profileLoaded = true;
                }
                if (profile == null || !profile.properties().containsKey(r.params().property())) {
                    continue;
                }
            }
            out.add(r);
        }
        return out;
    }

    /**
     * 该租户的产品是否有该类型的启用规则（不看范围与属性）。处理器在查设备映射之前先用它过滤掉没有规则的产品，
     * 免得没有规则的设备也去查库（spec 6.2）。
     *
     * @throws DataAccessResourceFailureException 缓存尚未成功加载过（不能当作「没有规则」，否则会丢掉状态）
     */
    public boolean hasAny(long tenantId, String productKey, RuleType type) {
        requireLoaded();
        TenantRules t = snapshot.tenants().get(tenantId);
        if (t == null) {
            return false;
        }
        for (AlarmRule r : t.byProduct().getOrDefault(productKey, List.of())) {
            if (r.type() == type && r.enabled()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按 id 取规则，包括已停用的（调用方自己检查 {@code enabled}）；不存在返回 empty。
     *
     * @throws DataAccessResourceFailureException 缓存尚未成功加载过
     */
    public Optional<AlarmRule> get(long tenantId, long ruleId) {
        requireLoaded();
        TenantRules t = snapshot.tenants().get(tenantId);
        return t == null ? Optional.empty() : Optional.ofNullable(t.byId().get(ruleId));
    }

    /**
     * 不带租户按规则 id 取规则（规则 id 全局唯一），包括已停用的；不存在返回 empty。
     * 供处理器的 {@code configVersion(instanceKey)} 使用：该回调只有实例键、没有事件的租户。
     *
     * @throws DataAccessResourceFailureException 缓存尚未成功加载过
     */
    public Optional<AlarmRule> byId(long ruleId) {
        requireLoaded();
        return Optional.ofNullable(snapshot.allById().get(ruleId));
    }

    private void requireLoaded() {
        if (!loaded) {
            throw new DataAccessResourceFailureException("告警规则缓存尚未加载");
        }
    }

    /**
     * 立即同步一次（启动与测试用）：读变更戳，重载有变化的租户，丢弃已没有规则的租户。
     * 单个租户重载失败不影响其他租户，处理完后抛出第一个失败（已成功的部分保留）；全部成功才置「已加载」。
     */
    public synchronized void refreshNow() {
        List<TenantStamp> current = TenantContext.callAsSystemQuietly(PURPOSE, stamps::stamps);
        Map<Long, TenantRules> before = snapshot.tenants();
        Map<Long, TenantRules> next = new HashMap<>();
        RuntimeException failure = null;
        int reloaded = 0;
        for (TenantStamp stamp : current) {
            TenantRules old = before.get(stamp.tenantId());
            if (old != null && old.stamp().equals(stamp)) {
                next.put(stamp.tenantId(), old);
                continue;
            }
            try {
                next.put(stamp.tenantId(), load(stamp));
                reloaded++;
            } catch (RuntimeException e) {
                if (old != null) {
                    next.put(stamp.tenantId(), old);
                }
                if (failure == null) {
                    failure = e;
                }
                log.warn("Alarm rule reload failed: tenant={} {}", stamp.tenantId(), e.toString());
            }
        }
        Map<Long, AlarmRule> index = new HashMap<>();
        next.values().forEach(t -> index.putAll(t.byId()));
        snapshot = new Snapshot(Map.copyOf(next), Map.copyOf(index));
        if (failure != null) {
            throw failure;
        }
        loaded = true;
        if (reloaded > 0) {
            log.info("Alarm rules reloaded: tenants={} total={}", reloaded,
                    next.values().stream().mapToInt(r -> r.byId().size()).sum());
        }
    }

    /** 以该租户身份读取其全部规则与产品标识；结构损坏的单条规则记 WARN 并跳过。 */
    private TenantRules load(TenantStamp stamp) {
        return TenantContext.callAs(stamp.tenantId(), () -> {
            List<AlarmRuleEntity> rows = rules.selectList(new LambdaQueryWrapper<AlarmRuleEntity>()
                    .orderByAsc(AlarmRuleEntity::getId));
            Map<Long, String> keys = new HashMap<>();
            if (!rows.isEmpty()) {
                for (Product p : products.selectBatchIds(rows.stream().map(AlarmRuleEntity::getProductId).distinct()
                        .toList())) {
                    keys.put(p.getId(), p.getProductKey());
                }
            }
            Map<Long, AlarmRule> byId = new HashMap<>();
            Map<String, List<AlarmRule>> byProduct = new HashMap<>();
            for (AlarmRuleEntity e : rows) {
                try {
                    AlarmRule rule = AlarmRule.of(e, keys.get(e.getProductId()));
                    byId.put(rule.id(), rule);
                    byProduct.computeIfAbsent(rule.productKey(), k -> new ArrayList<>()).add(rule);
                } catch (RuntimeException ex) {
                    log.warn("Alarm rule skipped, invalid stored definition: tenant={} rule={} {}", stamp.tenantId(),
                            e.getId(), ex.toString());
                }
            }
            byProduct.replaceAll((k, v) -> List.copyOf(v));
            return new TenantRules(stamp, Map.copyOf(byId), Map.copyOf(byProduct));
        });
    }

    /** 启动时全量加载一次（失败只记 WARN，由轮询继续重试），再启动轮询守护线程。幂等。 */
    @Override
    public synchronized void start() {
        if (timer != null && !timer.isShutdown()) {
            return;
        }
        try {
            refreshNow();
        } catch (RuntimeException e) {
            log.warn("Initial alarm rule load failed, will retry: {}", e.toString());
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "alarm-rule-cache");
            t.setDaemon(true);
            return t;
        });
        long interval = props.rulePoll().toMillis();
        timer.scheduleWithFixedDelay(this::pollQuietly, interval, interval, TimeUnit.MILLISECONDS);
    }

    /** 定时线程入口：任何失败都不能逃出（否则调度器静默取消后续执行）。 */
    private void pollQuietly() {
        try {
            refreshNow();
        } catch (RuntimeException e) {
            log.warn("Alarm rule poll failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Alarm rule poll failed unexpectedly, will retry next run", t);
        }
    }

    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null && !timer.isShutdown();
    }
}
