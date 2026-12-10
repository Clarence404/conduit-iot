package dev.conduit.common.bus;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 进程内持有的上行总线布局（spec 3.2），批量发布与单条发布共用同一个持有者。
 * <p>
 * 每次发布调用开始时用 {@link #begin()} 取一次布局并登记为「进行中」，整次调用只按这一个布局写，
 * 结束时关闭 {@link Lease}。{@link #refresh(String)}（transport 每 2 秒调用）读到新 epoch 时立即切换，
 * 之后开始的调用都写新流；等按其他 epoch（含「尚无布局」）开始的调用全部返回后，
 * 才向 store 报告本实例已切换（{@link BusLayoutStore#markSwitched}），报告失败下一次 refresh 补报。
 * 布局仍带上一 epoch（切换尚未封口、旧流尚未清除）期间，每次 refresh 都续报一次（SADD + 续期 TTL），
 * 防止切换窗口拖得比「已切换」集合的 7 天 TTL 还长时，各实例的报告过期、封口永远等不到。
 * <p>
 * 「从未读成功」与「确认没有布局」是两种状态：调用 {@link #requireInitialRead()} 后（transport），第一次读布局成功
 * （读到布局或确认布局键不存在）或 {@link #apply} 之前，{@link Lease#ready()} 为 false，总线据此让发布失败（不回 PUBACK，
 * 由 EMQX 重投），而不是按「尚无布局」写旧单流——升级完成后旧单流没有 server 读取，写进去的消息会在确认后静默丢失。
 * 默认（server 与测试）不要求先读，「尚无布局」即写旧单流。
 * <p>
 * 线程安全：{@code begin} / {@code Lease.close} 在合批线程与下行分发线程上调用，{@code refresh} 在分配器线程上调用，
 * 全部状态由同一把锁保护；锁内只做内存操作，读 store 与报告都在锁外。
 */
public class BusLayoutHolder {

    private static final Logger log = LoggerFactory.getLogger(BusLayoutHolder.class);

    /** 尚无布局时的调用登记在这个 epoch 下（旧单流即 epoch 0）。 */
    private static final long NO_LAYOUT_EPOCH = 0;
    /** 尚未就绪（从未读成功）的调用不写任何流，不登记、不挡报告。 */
    private static final long NOT_READY_EPOCH = -1;
    private static final long READ_WARN_INTERVAL_MILLIS = 60_000;
    private static final long REGRESS_WARN_INTERVAL_MILLIS = 600_000;

    private final BusLayoutStore store;
    private final Object lock = new Object();
    /** 当前布局；null 表示尚无布局。 */
    private BusLayout layout;
    /** epoch → 进行中的调用数（计数归零即移除）。 */
    private final Map<Long, Integer> inflight = new HashMap<>();
    /** 待报告「已切换」的 epoch；null 表示没有待报告的。 */
    private Long pendingReport;
    /** 最近一次报告成功的 epoch；切换未封口期间据此续报。 */
    private Long reportedEpoch;
    /** 是否要求第一次读成功之后才算就绪（transport）。 */
    private boolean requireInitialRead;
    /** 是否已读成功过（读到布局、确认布局键不存在，或被 apply 过）。 */
    private boolean readOnce;
    private long lastReadWarnAt = Long.MIN_VALUE;
    private long lastRegressWarnAt = Long.MIN_VALUE;

    /** @param store 布局存储（读布局、报告已切换） */
    public BusLayoutHolder(BusLayoutStore store) {
        this.store = Objects.requireNonNull(store);
    }

    /**
     * 要求第一次读布局成功之后才算就绪（transport 的分配器构造时调用）。之前开始的发布调用 {@link Lease#ready()} 为 false。
     */
    public void requireInitialRead() {
        synchronized (lock) {
            requireInitialRead = true;
        }
    }

    /** 是否就绪：不要求先读，或已读成功过一次（之后不再回退）。 */
    public boolean ready() {
        synchronized (lock) {
            return !requireInitialRead || readOnce;
        }
    }

    /** 当前布局；尚未读到任何布局时为空。 */
    public Optional<BusLayout> current() {
        synchronized (lock) {
            return Optional.ofNullable(layout);
        }
    }

    /**
     * 开始一次发布调用：取当前布局并对其 epoch 的进行中计数 +1。调用方必须在调用结束（成功或失败）时关闭返回的 Lease，
     * 否则该 epoch 的「已切换」报告会一直等下去。
     */
    public Lease begin() {
        synchronized (lock) {
            if (requireInitialRead && !readOnce) {
                return new Lease(null, NOT_READY_EPOCH, false);
            }
            long epoch = layout == null ? NO_LAYOUT_EPOCH : layout.epoch();
            inflight.merge(epoch, 1, Integer::sum);
            return new Lease(layout, epoch, true);
        }
    }

    /**
     * 读一次布局并按需切换、补报、续报。读失败或布局键缺失时沿用旧值（不停写），WARN 每分钟最多一条；
     * 读成功（含确认布局键不存在）即记为已读到，读失败不算。
     *
     * @param reporterInstanceId 本实例 id；非 null 时在旧 epoch 的调用全部返回后报告已切换，null 时从不报告（server 侧）
     */
    public void refresh(String reporterInstanceId) {
        try {
            Optional<BusLayout> read = store.read();
            read.ifPresent(this::apply);
            markRead();
        } catch (RuntimeException e) {
            warnReadFailure(e);
        }
        if (reporterInstanceId != null) {
            reportIfDrained(reporterInstanceId);
        }
    }

    /**
     * 直接设置布局（server 与测试使用）。epoch 高于当前时切换并记为待报告；epoch 相同只更新字段（如上一布局被清除）；
     * epoch 低于当前的布局一律忽略（epoch 单调不回退，读到旧值多半是读了过期副本），WARN 每 10 分钟最多一条。
     */
    public void apply(BusLayout newLayout) {
        Objects.requireNonNull(newLayout);
        boolean warn = false;
        synchronized (lock) {
            readOnce = true;
            BusLayout old = layout;
            if (old != null && newLayout.epoch() < old.epoch()) {
                long now = System.currentTimeMillis();
                warn = lastRegressWarnAt == Long.MIN_VALUE || now - lastRegressWarnAt >= REGRESS_WARN_INTERVAL_MILLIS;
                if (warn) {
                    lastRegressWarnAt = now;
                }
                if (warn) {
                    log.warn("Ignoring bus layout with older epoch {} (current epoch {})", newLayout.epoch(), old.epoch());
                }
                return;
            }
            layout = newLayout;
            if (old == null || old.epoch() != newLayout.epoch()) {
                pendingReport = newLayout.epoch();
                if (old != null) {
                    log.info("Bus layout switched: epoch {} (S={}) -> epoch {} (S={})",
                            old.epoch(), old.streams(), newLayout.epoch(), newLayout.streams());
                } else {
                    log.info("Bus layout loaded: epoch {} (S={})", newLayout.epoch(), newLayout.streams());
                }
            }
        }
    }

    private void markRead() {
        synchronized (lock) {
            readOnce = true;
        }
    }

    /**
     * 待报告的 epoch 之外已没有进行中的调用时报告；报告失败保留待报告状态，下一次 refresh 再试。
     * 没有待报告、但当前布局仍带上一 epoch 且本实例已报告过当前 epoch 时续报（失败只记 DEBUG，下一次再续）。
     */
    private void reportIfDrained(String instanceId) {
        Long epoch;
        boolean renew = false;
        synchronized (lock) {
            epoch = pendingReport;
            if (epoch == null) {
                if (layout == null || layout.prevEpoch() == null || !Objects.equals(reportedEpoch, layout.epoch())) {
                    return;
                }
                epoch = reportedEpoch;
                renew = true;
            } else {
                for (Map.Entry<Long, Integer> e : inflight.entrySet()) {
                    if (e.getKey() != epoch.longValue() && e.getValue() > 0) {
                        return;
                    }
                }
            }
        }
        try {
            store.markSwitched(epoch, instanceId);
        } catch (RuntimeException e) {
            if (renew) {
                log.debug("Failed to renew bus layout epoch {} switched report (will retry): {}", epoch, e.toString());
            } else {
                log.warn("Failed to report bus layout epoch {} switched (will retry): {}", epoch, e.toString());
            }
            return;
        }
        if (renew) {
            log.debug("Renewed bus layout epoch {} switched report for {}", epoch, instanceId);
            return;
        }
        synchronized (lock) {
            // 报告期间又切到了更新的 epoch 时保留新的待报告
            if (Objects.equals(pendingReport, epoch)) {
                pendingReport = null;
            }
            reportedEpoch = epoch;
        }
        log.info("Reported bus layout epoch {} switched for {}", epoch, instanceId);
    }

    private void warnReadFailure(RuntimeException e) {
        long now = System.currentTimeMillis();
        boolean warn;
        synchronized (lock) {
            warn = lastReadWarnAt == Long.MIN_VALUE || now - lastReadWarnAt >= READ_WARN_INTERVAL_MILLIS;
            if (warn) {
                lastReadWarnAt = now;
            }
        }
        if (warn) {
            log.warn("Failed to read bus layout, keeping the last one: {}", e.toString());
        } else {
            log.debug("Failed to read bus layout, keeping the last one: {}", e.toString());
        }
    }

    /** 关闭一次调用的登记；重复关闭无副作用（由 Lease 保证只减一次）。 */
    private void release(long epoch) {
        if (epoch == NOT_READY_EPOCH) {
            return;
        }
        synchronized (lock) {
            inflight.computeIfPresent(epoch, (k, v) -> v <= 1 ? null : v - 1);
        }
    }

    /**
     * 一次发布调用持有的布局登记。{@link #ready()} 为 false 表示持有者还从未读成功、这次调用不得写任何流；
     * 就绪时 {@link #layout()} 为空表示确认尚无布局（写旧单流）。关闭即登记结束。
     */
    public final class Lease implements AutoCloseable {

        private final BusLayout layout;
        private final long epoch;
        private final boolean ready;
        private boolean closed;

        private Lease(BusLayout layout, long epoch, boolean ready) {
            this.layout = layout;
            this.epoch = epoch;
            this.ready = ready;
        }

        /** 本次调用开始时持有者是否已就绪；false 时调用方必须让发布失败，不能写旧单流。 */
        public boolean ready() {
            return ready;
        }

        /** 本次调用使用的布局；空表示尚无布局。 */
        public Optional<BusLayout> layout() {
            return Optional.ofNullable(layout);
        }

        /** 结束登记（幂等）。 */
        @Override
        public void close() {
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
            }
            release(epoch);
        }
    }
}
