package dev.conduit.server.forward;

import dev.conduit.server.forward.sender.ForwardSender;
import dev.conduit.server.forward.sender.ForwardSender.Batch;
import dev.conduit.server.forward.sender.ForwardSender.Credentials;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.ForwardDispatchMapper;
import dev.conduit.server.tenant.system.ForwardDispatchMapper.Target;
import dev.conduit.server.tenant.system.ForwardDispatchMapper.Usage;
import dev.conduit.server.webhook.WebhookCrypto;
import dev.conduit.server.webhook.WebhookCrypto.UnreadableException;
import dev.conduit.server.webhook.WebhookCrypto.Use;
import dev.conduit.server.webhook.WebhookHttpClient.Result;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 数据转发的发送器（V0.7-B 第二批 spec 第 5、6 节）。重试、异常与试探的规则同事件推送的 {@code WebhookDispatcher}，不同之处：
 * 批次之间不保证先后；按占用空间而不是条数限制积压；送达后清空数据只留记录。线程与名额同事件推送分开，大量数据不挤占告警推送。
 *
 * <p>用平台线程而不是虚拟线程：Kafka 客户端在监视器里等待，JDK 21 上会钉住虚拟线程的载体线程，拖住规则处理与入库。
 * <p><b>至少一次</b>：发送成功、写结果之前进程退出时，租约到期后重发。日志不记完整地址、数据与凭据。
 */
@Component
public class ForwardDispatcher implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ForwardDispatcher.class);

    /** 跨租户系统模式的用途标识。 */
    static final String PURPOSE = "forward-dispatch";
    static final int PER_TARGET = 4;
    static final int PER_TENANT = 4;
    static final int MAX_TARGETS = 16;
    static final int BREAK_AFTER = 10;
    /** 目标正常时单批最多尝试次数。 */
    static final int MAX_ATTEMPTS = 10;
    /** 恢复后，积压的每批把已试次数压到这个值，至少再试 3 次才可能放弃。 */
    static final int ATTEMPTS_AFTER_RECOVERY = 7;
    static final Duration LEASE = Duration.ofSeconds(60);
    static final Duration PROBE_MIN = Duration.ofMinutes(1);
    static final Duration PROBE_MAX = Duration.ofMinutes(30);
    static final Duration CLEAN_INTERVAL = Duration.ofMinutes(1);
    static final Duration PURGE_INTERVAL = Duration.ofHours(1);
    /** 长连接闲置多久后关闭。 */
    static final Duration IDLE = Duration.ofMinutes(2);
    private static final int PURGE_BATCH = 5000;
    /** 一个转发积压到这么多批才合并；每次事务处理的行数与每轮最多的次数。 */
    static final int COMPACT_MIN = 64;
    private static final int COMPACT_ROWS = 500;
    private static final int COMPACT_ROUNDS = 100;
    /** 一个转发连续占用的最长时间，之后让出名额、下一轮再来。 */
    private static final Duration SLICE = Duration.ofSeconds(20);
    private static final Duration[] BACKOFF = {Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(1),
            Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofMinutes(30), Duration.ofHours(1)};
    /** 凭据解不开（更换过 CONDUIT_JWT_SECRET）。 */
    static final String SECRET_UNREADABLE = "SECRET_UNREADABLE";

    private final ForwardDispatchMapper mapper;
    private final WebhookCrypto crypto;
    private final Map<DataForward.Type, ForwardSender> senders = new EnumMap<>(DataForward.Type.class);
    private final ForwardProperties props;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeterRegistry meters;
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong abnormal = new AtomicLong();

    /** 本实例正在处理的转发 → 租户。 */
    private final Map<Long, Long> running = new ConcurrentHashMap<>();
    private Instant lastPurge;
    private ScheduledExecutorService timer;
    private volatile ExecutorService workers = Executors.newCachedThreadPool(daemon("forward-worker"));

    public ForwardDispatcher(ForwardDispatchMapper mapper, WebhookCrypto crypto, List<ForwardSender> senders,
                             ForwardProperties props, TransactionTemplate tx, Clock clock, MeterRegistry meters) {
        this.mapper = mapper;
        this.crypto = crypto;
        senders.forEach(s -> this.senders.put(s.type(), s));
        this.props = props;
        this.tx = tx;
        this.clock = clock;
        this.meters = meters;
        Gauge.builder("conduit.forward.pending", pending, AtomicLong::get).description("待转发的数据条数").register(meters);
        Gauge.builder("conduit.forward.abnormal", abnormal, AtomicLong::get).description("异常的转发目标数").register(meters);
    }

    private static ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    @Override
    public synchronized void start() {
        if (!props.dispatcherEnabled() || isRunning()) {
            return;
        }
        if (workers.isShutdown()) {
            workers = Executors.newCachedThreadPool(daemon("forward-worker"));
        }
        timer = Executors.newScheduledThreadPool(2, daemon("forward-dispatcher"));
        timer.scheduleWithFixedDelay(this::cleanQuietly, CLEAN_INTERVAL.toMillis(), CLEAN_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
        timer.scheduleWithFixedDelay(this::runQuietly, props.poll().toMillis(), props.poll().toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
        workers.shutdownNow();
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null && !timer.isShutdown();
    }

    private void runQuietly() {
        try {
            for (Target t : due()) {
                if (tryEnter(t)) {
                    workers.submit(() -> {
                        try {
                            drain(t);
                        } catch (RuntimeException e) {
                            log.warn("Data forward failed: forward={} error={}", t.id(), e.getClass().getSimpleName());
                        } finally {
                            running.remove(t.id());
                        }
                    });
                }
            }
            senders.values().forEach(s -> s.closeIdle(IDLE));
        } catch (RuntimeException e) {
            log.warn("Data forward round failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Data forward round failed unexpectedly, will retry next run", t);
        }
    }

    /** 收尾与合并在自己的线程上：积压大时要扫描很多行，不能挡住派发。 */
    private void cleanQuietly() {
        try {
            clean();
            compact();
        } catch (RuntimeException e) {
            log.warn("Data forward cleanup failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Data forward cleanup failed unexpectedly, will retry next run", t);
        }
    }

    /**
     * 合并积压中的小批：每条流每 5 秒各存一批，设备不多时一批只有几条，对方宕机几小时就会攒出几十万行。
     * 合并后行数、空间与恢复时的请求数都大幅减少。只动从没发送过的。
     */
    void compact() {
        for (long id : system(() -> mapper.crowded(COMPACT_MIN))) {
            long after = 0;
            int merged = 0;
            for (int round = 0; round < COMPACT_ROUNDS; round++) {
                long from = after;
                long[] next = {-1, 0};
                tx.executeWithoutResult(s -> {
                    List<ForwardBatch> rows = system(() -> mapper.lockSmall(id, from, ForwardTap.BATCH_RECORDS / 2, COMPACT_ROWS));
                    if (rows.size() == COMPACT_ROWS) {
                        next[0] = rows.getLast().getId();
                    }
                    next[1] = merge(rows);
                });
                merged += (int) next[1];
                if (next[0] < 0) {
                    break;
                }
                after = next[0];
            }
            if (merged > 0) {
                log.info("Data forward batches merged: forward={} removed={}", id, merged);
            }
        }
    }

    /** 依次并成不超过一批上限的组，返回减少的行数。 */
    private int merge(List<ForwardBatch> rows) {
        int removed = 0;
        List<ForwardBatch> group = new ArrayList<>();
        List<byte[]> records = new ArrayList<>();
        int size = 0;
        for (ForwardBatch b : rows) {
            List<byte[]> own;
            try {
                own = ForwardBody.unpack(b.getBody()).stream().map(r -> r.getBytes(StandardCharsets.UTF_8)).toList();
            } catch (RuntimeException e) {
                continue; // 损坏的留给发送时记失败
            }
            int bytes = own.stream().mapToInt(r -> r.length).sum();
            if (!group.isEmpty() && (records.size() + own.size() > ForwardTap.BATCH_RECORDS || size + bytes > ForwardTap.BATCH_BYTES)) {
                removed += write(group, records);
                group = new ArrayList<>();
                records = new ArrayList<>();
                size = 0;
            }
            group.add(b);
            records.addAll(own);
            size += bytes;
        }
        return removed + write(group, records);
    }

    private int write(List<ForwardBatch> group, List<byte[]> records) {
        if (group.size() < 2) {
            return 0;
        }
        byte[] body = ForwardBody.pack(records);
        OffsetDateTime first = group.stream().map(ForwardBatch::getFirstTs).min(OffsetDateTime::compareTo).orElseThrow();
        OffsetDateTime last = group.stream().map(ForwardBatch::getLastTs).max(OffsetDateTime::compareTo).orElseThrow();
        List<Long> rest = group.stream().skip(1).map(ForwardBatch::getId).toList();
        system(() -> mapper.merged(group.getFirst().getId(), body, body.length, records.size(), first, last));
        system(() -> mapper.deleteMerged(rest));
        return rest.size();
    }

    private List<Target> due() {
        OffsetDateTime now = now();
        return system(() -> mapper.dueTargets(now));
    }

    /** 本实例的名额：同一转发一个任务，每租户与总数有上限。只由定时线程调用。 */
    private boolean tryEnter(Target t) {
        if (running.size() >= MAX_TARGETS || running.containsKey(t.id())
                || running.values().stream().filter(x -> x == t.tenantId()).count() >= PER_TENANT) {
            return false;
        }
        running.put(t.id(), t.tenantId());
        return true;
    }

    /** 同步执行一轮：逐个处理全部到期的转发（测试用）。返回尝试发送的批数。 */
    int runOnce() {
        int n = 0;
        for (Target t : due()) {
            n += drain(t);
        }
        return n;
    }

    /** 处理一个转发：反复认领并并发发送，直到没有到期的、转为异常或用满时间片。 */
    private int drain(Target t) {
        Instant until = Instant.now().plus(SLICE);
        int total = 0;
        if (t.probing()) {
            OffsetDateTime now = now();
            // 先占住试探机会，结果回来后再按连续失败次数定下一次
            if (system(() -> mapper.takeProbe(t.id(), now, now.plus(PROBE_MIN))) == 0) {
                return 0;
            }
            List<ForwardBatch> one = system(() -> mapper.claimProbe(t.id(), now, now.plus(LEASE), now.minus(LEASE)));
            sendAll(t, one);
            return one.size();
        }
        while (!Thread.currentThread().isInterrupted()) {
            OffsetDateTime now = now();
            List<ForwardBatch> batches = system(() -> mapper.claim(t.id(), now, now.plus(LEASE), PER_TARGET));
            if (batches.isEmpty()) {
                break;
            }
            total += batches.size();
            if (!sendAll(t, batches) || Instant.now().isAfter(until)) {
                break;
            }
        }
        return total;
    }

    /** 并发发送几批并等全部结束；返回 false 表示转发已不可用（停用、删除、凭据解不开或转为异常），不再继续认领。 */
    private boolean sendAll(Target t, List<ForwardBatch> batches) {
        if (batches.isEmpty()) {
            return false;
        }
        DataForward f = system(() -> mapper.config(t.id()));
        if (f == null) {
            return false; // 刚被停用或删除：停用时批次已放弃
        }
        Credentials credentials;
        try {
            credentials = credentials(f);
        } catch (UnreadableException e) {
            OffsetDateTime later = now().plus(PROBE_MAX);
            batches.forEach(b -> system(() -> mapper.release(b.getId(), b.getNextAttemptAt(), later)));
            system(() -> mapper.probeLater(t.id(), later, SECRET_UNREADABLE, 0));
            log.warn("Data forward credentials unreadable, paused: forward={}", t.id());
            return false;
        }
        String tenant = system(() -> mapper.tenantCode(t.tenantId()));
        List<Future<Boolean>> futures = batches.stream()
                .map(b -> workers.submit(() -> sendOne(f, credentials, tenant, b))).toList();
        List<Boolean> open = new ArrayList<>();
        for (Future<Boolean> x : futures) {
            try {
                open.add(x.get());
            } catch (ExecutionException e) {
                // 单批出错（多为写结果时数据库不可用）：租约到期后重发
                log.warn("Data forward batch failed unexpectedly: forward={} error={}", t.id(),
                        e.getCause().getClass().getSimpleName());
                open.add(false);
            } catch (InterruptedException e) {
                futures.forEach(y -> y.cancel(true));
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return open.stream().allMatch(b -> b);
    }

    /** 解密一个转发的全部凭据；过渡期内带旧签名密钥。 */
    Credentials credentials(DataForward f) throws UnreadableException {
        long tenant = f.getTenantId();
        return new Credentials(crypto.decrypt(tenant, Use.SECRET, f.getSecretEnc()),
                f.getPrevSecretUntil() != null && f.getPrevSecretUntil().isAfter(now())
                        ? crypto.decrypt(tenant, Use.SECRET, f.getPrevSecretEnc()) : null,
                crypto.decrypt(tenant, Use.AUTHORIZATION, f.getAuthorizationEnc()),
                crypto.decrypt(tenant, Use.PASSWORD, f.getPasswordEnc()));
    }

    /** 发送并只返回结果，不写库；测试发送也用它。 */
    Result post(DataForward f, Credentials credentials, Batch batch) {
        return senders.get(f.getType()).send(f, credentials, batch);
    }

    /** 发送一批并写结果。返回 false 表示转发转为异常。 */
    private boolean sendOne(DataForward f, Credentials credentials, String tenant, ForwardBatch b) {
        List<String> records;
        try {
            records = ForwardBody.unpack(b.getBody());
        } catch (RuntimeException e) {
            log.error("Data forward batch unreadable, marked failed: forward={} batch={}", f.getId(), b.getId());
            system(() -> mapper.lost(b.getId(), b.getNextAttemptAt(), now()));
            return true;
        }
        Result r = post(f, credentials, new Batch(b.getUid().toString(), "telemetry", tenant, records));
        if (Thread.currentThread().isInterrupted()) {
            return false; // 正在停止：结果不可信，租约到期后重发
        }
        meters.timer("conduit.forward.batches", "type", f.getType().name(), "result", r.ok() ? "ok" : r.error())
                .record(Duration.ofMillis(r.durationMs()));
        OffsetDateTime now = now();
        long id = f.getId();
        if (r.ok()) {
            meters.counter("conduit.forward.records", "type", f.getType().name()).increment(b.getRecords());
            system(() -> mapper.sent(b.getId(), b.getNextAttemptAt(), r.httpStatus(), r.durationMs(), now));
            if (Boolean.TRUE.equals(system(() -> mapper.healthy(id, now, r.httpStatus())))) {
                int woken = system(() -> mapper.wake(id, now, now.minus(LEASE), ATTEMPTS_AFTER_RECOVERY));
                log.info("Data forward recovered: forward={} woken={}", id, woken);
            }
            return true;
        }
        boolean probing = f.getProbeAt() != null;
        system(() -> mapper.fail(b.getId(), b.getNextAttemptAt(), r.error(), r.httpStatus(), r.durationMs(),
                now.plus(backoff(b.getAttempts() + 1)), MAX_ATTEMPTS, BREAK_AFTER, now));
        Integer failures = system(() -> mapper.unhealthy(id, now, r.error(), r.httpStatus(), probing, BREAK_AFTER));
        if (failures == null || failures < BREAK_AFTER) {
            return true;
        }
        system(() -> mapper.probeLater(id, now.plus(probeDelay(failures)), r.error(), failures));
        if (!probing) {
            log.warn("Data forward marked abnormal after {} consecutive failures: forward={} error={}", failures, id, r.error());
        }
        return false;
    }

    /** 第 n 次失败后等多久。 */
    static Duration backoff(int attempt) {
        return BACKOFF[Math.min(Math.max(attempt, 1), BACKOFF.length) - 1];
    }

    /** 异常期间的试探间隔：1 分钟起翻倍，封顶 30 分钟。 */
    static Duration probeDelay(int failures) {
        Duration d = PROBE_MIN.multipliedBy(1L << Math.min(Math.max(failures - BREAK_AFTER, 0), 5));
        return d.compareTo(PROBE_MAX) > 0 ? PROBE_MAX : d;
    }

    /** 每分钟：到期、停用残留、超出空间上限的收尾，刷新指标；每小时删除过期记录。 */
    void clean() {
        Instant instant = clock.instant();
        OffsetDateTime now = now();
        int expired = system(() -> mapper.expire(now));
        int disabled = system(() -> mapper.abandonDisabled(now));
        int dropped = 0;
        long cap = props.maxBacklog().toBytes();
        for (Usage u : system(() -> mapper.overCap(cap))) {
            // 先清最早的失败数据，还不够再丢最早的积压
            system(() -> mapper.dropFailedBodies(u.id(), Math.max(0, cap - u.pending())));
            if (u.pending() > cap) {
                int n = system(() -> mapper.dropBacklog(u.id(), cap, now, now.minus(LEASE)));
                log.warn("Data forward backlog over limit, dropped the oldest batches: forward={} batches={}", u.id(), n);
                dropped += n;
            }
        }
        int purged = 0;
        if (lastPurge == null || !instant.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
            int n;
            do {
                n = system(() -> mapper.purge(now.minus(props.sentRetention()), now.minus(props.failedRetention()), PURGE_BATCH));
                purged += n;
            } while (n >= PURGE_BATCH);
            system(() -> mapper.purgeStats(now.minus(props.failedRetention())));
            lastPurge = instant;
        }
        pending.set(system(mapper::pendingRecords));
        abnormal.set(system(mapper::abnormalCount));
        if (expired + disabled + dropped + purged > 0) {
            log.info("Data forward batches cleaned: expired={} disabled={} dropped={} purged={}", expired, disabled, dropped, purged);
        }
    }

    /** 数据库时间精度为微秒：令牌比对要求写入值与读回值相等。 */
    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static <T> T system(Supplier<T> action) {
        return TenantContext.callAsSystemQuietly(PURPOSE, action);
    }
}
