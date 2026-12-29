package dev.conduit.server.shadow;

import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ShadowSweepMapper;
import dev.conduit.server.tenant.system.ShadowSweepMapper.DueShadow;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.thingmodel.ThingModelCache;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 设备影子重发清扫（V0.4-A2 spec 6.2 第 4 条），自带一个守护线程，不启用全局 {@code @EnableScheduling}；结构参照 A1 的
 * {@code CommandSweeper}，两者各用各的线程。
 *
 * <p>每 {@code conduit.shadow.sweep-interval}（默认 10 秒）一轮：经 {@code TenantContext.callAsSystemQuietly("shadow-sweep", …)}
 * 用 tenant.system 包中的 {@link ShadowSweepMapper#findDue} 跨租户、按设备 id 分页查出到期的影子（设备启用且租户 ACTIVE、
 * 未确认、当前版本未被拒绝、距上次下发已超过退避），按 Redis 在线状态过滤掉离线设备，对其余设备先复查设备与租户仍启用（{@link ShadowSweepMapper#isSendable}），再在<b>各自的租户上下文</b>中重读影子行并非强制下发
 * （{@link ShadowPublisher}，markSent 受租户拦截器过滤）。
 *
 * <p>每轮最多处理 {@code batch}（默认 500）台在线设备，最多扫 {@value #MAX_PAGES_PER_ROUND} 页（每页 batch 行）。
 * 游标（上次看到的设备 id）跨轮保留、到头回绕：离线设备的影子不会被下发、一直「到期」，若每轮都从头取，
 * 积压的离线设备会占满每一轮，在线设备反而轮不到。游标只在本实例内存中，重启从头开始。
 *
 * <p>并发：认领是带条件的 UPDATE，并比较读到的 last_sent_at，多个 server 实例同时清扫，同一设备一轮只下发一次。
 * 单台设备失败（数据库、Redis）不影响其余设备，本轮结束时汇总记一行 WARN。
 * <p>日志：进入系统模式只记 DEBUG；一轮确有下发时记一行 INFO（台数），否则 DEBUG。
 */
@Component
public class ShadowResendSweeper {

    private static final Logger log = LoggerFactory.getLogger(ShadowResendSweeper.class);

    /** 每轮最多扫描的页数（每页 batch 行），限制大量离线积压时一轮的开销。 */
    static final int MAX_PAGES_PER_ROUND = 10;

    /**
     * 一轮的结果。
     *
     * @param due    扫描到的到期影子数（含离线）
     * @param online 其中在线、尝试下发的设备数（不超过 batch）
     * @param sent   实际写入下行流的台数
     * @param failed 下发失败的台数
     */
    record Result(int due, int online, int sent, int failed) {
    }

    private final ShadowSweepMapper sweep;
    private final ShadowStore store;
    private final ShadowPublisher publisher;
    private final PresenceStore presence;
    private final ThingModelCache thingModels;
    private final ShadowProperties props;
    private final Clock clock;
    private ScheduledExecutorService timer;
    /** 分页游标：下一页从 device_id 大于它的行开始；0 表示从头。只在持有本对象锁时读写。 */
    private long cursor;

    public ShadowResendSweeper(ShadowSweepMapper sweep, ShadowStore store, ShadowPublisher publisher,
                               PresenceStore presence, ThingModelCache thingModels, ShadowProperties props,
                               Clock clock) {
        this.sweep = sweep;
        this.store = store;
        this.publisher = publisher;
        this.presence = presence;
        this.thingModels = thingModels;
        this.props = props;
        this.clock = clock;
    }

    /** 启动清扫线程（守护线程，不阻止 JVM 退出），首轮在一个间隔之后执行。幂等：已在运行时不再新建线程池。 */
    @PostConstruct
    public synchronized void start() {
        if (timer != null && !timer.isShutdown()) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "shadow-resend-sweeper");
            t.setDaemon(true);
            return t;
        });
        long interval = props.sweepInterval().toMillis();
        timer.scheduleWithFixedDelay(this::runQuietly, interval, interval, TimeUnit.MILLISECONDS);
        log.debug("Shadow resend sweeper started: interval={} batch={} backoff={}..{}", props.sweepInterval(),
                props.batch(), props.backoffBase(), props.backoffMax());
    }

    /** 停止清扫线程；之后可再次 {@link #start()}。 */
    @PreDestroy
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    /**
     * 定时线程的入口：任何失败都不能让异常逃出——ScheduledExecutorService 会因此静默取消后续执行。
     * 运行时异常（多为数据库或 Redis 暂时不可用）记 WARN；其他 Throwable 记 ERROR（含堆栈）。下一轮照常执行。
     */
    void runQuietly() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("Shadow resend sweep failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Shadow resend sweep failed unexpectedly, will retry next run", t);
        }
    }

    /**
     * 执行一轮：从游标处逐页查到期影子 → 过滤在线 → 逐台在其租户内重读并下发，直到处理满 batch 台在线设备、
     * 扫完 {@value #MAX_PAGES_PER_ROUND} 页或到达末尾（游标回到开头）。
     * 查到期或读在线状态失败时整轮抛出（由 {@link #runQuietly} 记 WARN，游标停在已处理的位置）；单台下发失败只计数。
     */
    synchronized Result runOnce() {
        Instant now = clock.instant();
        double base = seconds(props.backoffBase());
        double cap = seconds(props.backoffMax());
        int due = 0;
        int online = 0;
        int sent = 0;
        int failed = 0;
        RuntimeException lastFailure = null;
        boolean wrapped = false;
        boolean done = false;
        long start = cursor;
        for (int page = 0; page < MAX_PAGES_PER_ROUND && online < props.batch() && !done; page++) {
            long after = cursor;
            List<DueShadow> rows = TenantContext.callAsSystemQuietly("shadow-sweep",
                    () -> sweep.findDue(now, base, cap, after, props.batch()));
            if (rows.isEmpty()) {
                cursor = 0;
                if (after == 0 || wrapped) {
                    break;
                }
                wrapped = true;
                continue;
            }
            Map<String, Presence> states = presence.getAll(rows.stream().map(DueShadow::deviceKey).toList());
            for (DueShadow row : rows) {
                if (online >= props.batch()) {
                    break;
                }
                if (wrapped && row.deviceId() > start) {
                    // 回绕后又回到本轮起点：这一圈已看完
                    done = true;
                    break;
                }
                due++;
                cursor = row.deviceId();
                Presence p = states.get(row.deviceKey());
                if (p == null || !p.reachable()) {
                    continue;
                }
                online++;
                try {
                    if (resend(row, now)) {
                        sent++;
                    }
                } catch (RuntimeException e) {
                    failed++;
                    lastFailure = e;
                }
            }
            if (!done && rows.size() < props.batch() && online < props.batch()) {
                // 到达末尾：下一页（或下一轮）从头开始；本轮已回绕过一次就停
                cursor = 0;
                if (wrapped || after == 0) {
                    break;
                }
                wrapped = true;
            }
        }
        if (sent > 0) {
            log.info("Shadow resend sweep: sent={}", sent);
        } else {
            log.debug("Shadow resend sweep: due={} online={} sent=0", due, online);
        }
        if (failed > 0) {
            log.warn("Shadow resend failed for {} device(s), will retry next round: {}", failed,
                    String.valueOf(lastFailure));
        }
        return new Result(due, online, sent, failed);
    }

    /**
     * 先复查设备仍启用、租户仍为 ACTIVE（findDue 之后可能刚被停用；系统模式下按主键查），再在设备租户内重读影子并非强制下发。
     * 设备或租户已停用、行已不在（设备删除）或状态已变（已确认 / 被认领）时返回 false。
     */
    private boolean resend(DueShadow row, Instant now) {
        if (!TenantContext.callAsSystemQuietly("shadow-sweep",
                () -> sweep.isSendable(row.tenantId(), row.deviceId()))) {
            return false;
        }
        return TenantContext.callAs(row.tenantId(), () -> store.find(row.deviceId())
                .map(shadow -> publisher.publish(shadow, row.productKey(), row.deviceKey(), model(row.productKey()),
                        now, false))
                .orElse(false));
    }

    private Map<String, PropertySpec> model(String productKey) {
        return thingModels.find(productKey).map(ProductProfile::properties).orElse(Map.of());
    }

    private static double seconds(Duration d) {
        return d.toMillis() / 1000.0;
    }
}
