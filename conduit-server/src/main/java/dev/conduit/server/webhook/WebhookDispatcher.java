package dev.conduit.server.webhook;

import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.WebhookDispatchMapper;
import dev.conduit.server.tenant.system.WebhookDispatchMapper.AlarmSource;
import dev.conduit.server.tenant.system.WebhookDispatchMapper.DeviceSource;
import dev.conduit.server.tenant.system.WebhookDispatchMapper.Target;
import dev.conduit.server.webhook.WebhookCrypto.UnreadableException;
import dev.conduit.server.webhook.WebhookCrypto.Use;
import dev.conduit.server.webhook.WebhookHttpClient.Result;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 事件推送的发送器（V0.7-B spec 第 5 节）。定时线程只找「有活可干」的推送，每个推送交给自己的虚拟线程：一次认领最多
 * {@value #PER_TARGET} 条并发发送。慢的地址只占住自己那一个任务，别的推送照常；每租户最多 {@value #PER_TENANT} 个、
 * 本实例最多 {@value #MAX_TARGETS} 个推送同时在发。
 *
 * <p><b>至少一次</b>：发送成功、写结果之前进程退出时，租约到期后重发，报文与编号不变。
 * <p><b>重试</b>：10 秒、30 秒、1 / 5 / 15 / 30 分钟，之后每小时，直到事件后 72 小时。
 * <p><b>异常</b>：连续失败 {@value #BREAK_AFTER} 次后只按 1～30 分钟的间隔试探一条，成功一次即恢复并放行全部积压。
 * 日志不记完整地址、报文与密钥。
 */
@Component
public class WebhookDispatcher implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WebhookDispatcher.class);

    /** 跨租户系统模式的用途标识。 */
    static final String PURPOSE = "webhook-dispatch";
    static final int PER_TARGET = 4;
    static final int PER_TENANT = 4;
    static final int MAX_TARGETS = 32;
    static final int BREAK_AFTER = 10;
    /** 地址正常时单条最多尝试次数。 */
    static final int MAX_ATTEMPTS = 10;
    /** 地址恢复后，积压的每条把已试次数压到这个值，至少再试 3 次才可能放弃。 */
    static final int ATTEMPTS_AFTER_RECOVERY = 7;
    static final int BACKLOG_CAP = 10_000;
    static final Duration LEASE = Duration.ofSeconds(60);
    static final Duration PROBE_MIN = Duration.ofMinutes(1);
    static final Duration PROBE_MAX = Duration.ofMinutes(30);
    static final Duration CLEAN_INTERVAL = Duration.ofMinutes(1);
    static final Duration PURGE_INTERVAL = Duration.ofHours(24);
    private static final int PURGE_BATCH = 5000;
    /** 一个推送连续占用的最长时间，之后让出名额、下一轮再来。 */
    private static final Duration SLICE = Duration.ofSeconds(20);
    private static final Duration[] BACKOFF = {Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(1),
            Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofMinutes(30), Duration.ofHours(1)};
    /** 密钥解不开（更换过 CONDUIT_JWT_SECRET）。 */
    static final String SECRET_UNREADABLE = "SECRET_UNREADABLE";
    static final String SOURCE_DELETED = "SOURCE_DELETED";

    private final WebhookDispatchMapper mapper;
    private final WebhookHttpClient client;
    private final WebhookCrypto crypto;
    private final WebhookPayloads payloads;
    private final WebhookProperties props;
    private final Clock clock;
    private final MeterRegistry meters;
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong abnormal = new AtomicLong();

    /** 本实例正在处理的推送 → 租户。 */
    private final Map<Long, Long> running = new ConcurrentHashMap<>();
    private Instant lastClean;
    private Instant lastPurge;
    private ScheduledExecutorService timer;
    private ExecutorService workers;

    public WebhookDispatcher(WebhookDispatchMapper mapper, WebhookHttpClient client, WebhookCrypto crypto,
                             WebhookPayloads payloads, WebhookProperties props, Clock clock, MeterRegistry meters) {
        this.mapper = mapper;
        this.client = client;
        this.crypto = crypto;
        this.payloads = payloads;
        this.props = props;
        this.clock = clock;
        this.meters = meters;
        Gauge.builder("conduit.push.pending", pending, AtomicLong::get).description("待发送的推送记录数").register(meters);
        Gauge.builder("conduit.push.abnormal", abnormal, AtomicLong::get).description("异常的推送地址数").register(meters);
    }

    @Override
    public synchronized void start() {
        if (!props.dispatcherEnabled() || isRunning()) {
            return;
        }
        workers = Executors.newVirtualThreadPerTaskExecutor();
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "webhook-dispatcher");
            t.setDaemon(true);
            return t;
        });
        long interval = props.poll().toMillis();
        timer.scheduleWithFixedDelay(this::runQuietly, interval, interval, TimeUnit.MILLISECONDS);
    }

    /** 停止：中断在途请求，未写结果的记录租约到期后由任一实例重发。 */
    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
            workers.shutdownNow();
        }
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
                            log.warn("Webhook dispatch failed: webhook={} error={}", t.id(), e.getClass().getSimpleName());
                        } finally {
                            running.remove(t.id());
                        }
                    });
                }
            }
            clean();
        } catch (RuntimeException e) {
            log.warn("Webhook dispatch round failed: {}", e.toString());
        } catch (Throwable t) {
            log.error("Webhook dispatch round failed unexpectedly, will retry next run", t);
        }
    }

    private List<Target> due() {
        OffsetDateTime now = now();
        return system(() -> mapper.dueTargets(now));
    }

    /** 本实例的名额：同一推送一个任务，每租户与总数有上限。只由定时线程调用。 */
    private boolean tryEnter(Target t) {
        if (running.size() >= MAX_TARGETS || running.containsKey(t.id())
                || running.values().stream().filter(x -> x == t.tenantId()).count() >= PER_TENANT) {
            return false;
        }
        running.put(t.id(), t.tenantId());
        return true;
    }

    /** 同步执行一轮：逐个处理全部到期的推送（测试用）。返回尝试发送的条数。 */
    int runOnce() {
        int sent = 0;
        for (Target t : due()) {
            sent += drain(t);
        }
        return sent;
    }

    /** 处理一个推送：反复认领并并发发送，直到没有到期的、转为异常或用满时间片。 */
    private int drain(Target t) {
        Instant until = Instant.now().plus(SLICE);
        int total = 0;
        if (t.probing()) {
            OffsetDateTime now = now();
            // 先占住试探机会，结果回来后再按连续失败次数定下一次
            if (system(() -> mapper.takeProbe(t.id(), now, now.plus(PROBE_MIN))) == 0) {
                return 0;
            }
            List<WebhookDelivery> one = system(() -> mapper.claimProbe(t.id(), now, now.plus(LEASE), now.minus(LEASE)));
            sendAll(t, one);
            return one.size();
        }
        while (!Thread.currentThread().isInterrupted()) {
            OffsetDateTime now = now();
            List<WebhookDelivery> batch = system(() -> mapper.claim(t.id(), now, now.plus(LEASE), PER_TARGET));
            if (batch.isEmpty()) {
                break;
            }
            total += batch.size();
            if (!sendAll(t, batch) || Instant.now().isAfter(until)) {
                break;
            }
        }
        return total;
    }

    /** 并发发送一批并等全部结束；返回 false 表示推送已不可用（停用、删除、密钥解不开或转为异常），不再继续认领。 */
    private boolean sendAll(Target t, List<WebhookDelivery> batch) {
        if (batch.isEmpty()) {
            return false;
        }
        Webhook w = system(() -> mapper.config(t.id()));
        if (w == null) {
            return false; // 刚被停用或删除：停用时记录已放弃
        }
        String secret;
        String previous;
        String authorization;
        try {
            secret = crypto.decrypt(w.getTenantId(), Use.SECRET, w.getSecretEnc());
            previous = w.getPrevSecretUntil() != null && w.getPrevSecretUntil().isAfter(now())
                    ? crypto.decrypt(w.getTenantId(), Use.SECRET, w.getPrevSecretEnc()) : null;
            authorization = crypto.decrypt(w.getTenantId(), Use.AUTHORIZATION, w.getAuthorizationEnc());
        } catch (UnreadableException e) {
            OffsetDateTime later = now().plus(PROBE_MAX);
            batch.forEach(d -> system(() -> mapper.release(d.getId(), d.getNextAttemptAt(), later)));
            system(() -> mapper.probeLater(t.id(), later, SECRET_UNREADABLE, 0));
            log.warn("Webhook secret unreadable, delivery paused: webhook={}", t.id());
            return false;
        }
        Sender sender = new Sender(w, URI.create(w.getUrl()), secret, previous, authorization);
        List<Boolean> open = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> futures = batch.stream().map(d -> pool.submit(() -> sendOne(sender, d))).toList();
            for (Future<Boolean> f : futures) {
                try {
                    open.add(f.get());
                } catch (java.util.concurrent.ExecutionException e) {
                    // 单条出错（多为写结果时数据库不可用）：租约到期后重发
                    log.warn("Webhook delivery failed unexpectedly: webhook={} error={}", t.id(),
                            e.getCause().getClass().getSimpleName());
                    open.add(false);
                } catch (InterruptedException e) {
                    pool.shutdownNow();
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return open.stream().allMatch(b -> b);
    }

    /** 一批共用的发送参数。 */
    private record Sender(Webhook webhook, URI uri, String secret, String previous, String authorization) {
    }

    /** 发送一条并写结果。返回 false 表示推送转为异常。 */
    private boolean sendOne(Sender s, WebhookDelivery d) {
        String body = d.getBody();
        if (body == null) {
            body = render(d);
            if (body == null) {
                system(() -> mapper.finish(d.getId(), d.getNextAttemptAt(), WebhookDelivery.ABANDONED, 0, SOURCE_DELETED,
                        null, null, now()));
                return true;
            }
            String rendered = body;
            if (system(() -> mapper.saveBody(d.getId(), d.getNextAttemptAt(), rendered)) == 0) {
                return true; // 已失去租约或已被停用
            }
        }
        Result r = post(s, d.getUid().toString(), d.getEvent(), body);
        if (Thread.currentThread().isInterrupted()) {
            return false; // 正在停止：结果不可信，租约到期后重发
        }
        meters.timer("conduit.push.deliveries", "result", r.ok() ? "ok" : r.error()).record(Duration.ofMillis(r.durationMs()));
        OffsetDateTime now = now();
        long id = s.webhook().getId();
        if (r.ok()) {
            system(() -> mapper.finish(d.getId(), d.getNextAttemptAt(), WebhookDelivery.SENT, 1, null, r.httpStatus(),
                    r.durationMs(), now));
            boolean recovered = Boolean.TRUE.equals(system(() -> mapper.healthy(id, now, r.httpStatus())));
            if (recovered) {
                int woken = system(() -> mapper.wake(id, now, now.minus(LEASE), ATTEMPTS_AFTER_RECOVERY));
                log.info("Webhook recovered: webhook={} pending={}", id, woken);
            }
            return true;
        }
        int attempt = d.getAttempts() + 1;
        boolean probing = s.webhook().getProbeAt() != null;
        system(() -> mapper.fail(d.getId(), d.getNextAttemptAt(), r.error(), r.httpStatus(), r.durationMs(),
                now.plus(backoff(attempt)), MAX_ATTEMPTS, BREAK_AFTER, now));
        Integer failures = system(() -> mapper.unhealthy(id, now, r.error(), r.httpStatus(), probing, BREAK_AFTER));
        if (failures == null || failures < BREAK_AFTER) {
            return true;
        }
        system(() -> mapper.probeLater(id, now.plus(probeDelay(failures)), r.error(), failures));
        if (!probing) {
            log.warn("Webhook marked abnormal after {} consecutive failures: webhook={} error={}", failures, id, r.error());
        }
        return false;
    }

    /** 首次发送前生成报文；来源已删除返回 null。 */
    private String render(WebhookDelivery d) {
        if (d.getEvent().startsWith("alarm.")) {
            AlarmSource s = system(() -> mapper.alarmSource(d.getId()));
            return s == null ? null : payloads.alarm(d, s);
        }
        DeviceSource s = system(() -> mapper.deviceSource(d.getId()));
        return s == null ? null : payloads.device(d, s);
    }

    private Result post(Sender s, String uid, String event, String body) {
        return post(s.uri(), s.secret(), s.previous(), s.authorization(), uid, event, body);
    }

    /** 加上事件、编号、时间戳与签名头后发送；测试发送也用它。 */
    public Result post(URI uri, String secret, String previous, String authorization, String uid, String event, String body) {
        long timestamp = clock.instant().getEpochSecond();
        Map<String, String> headers = new LinkedHashMap<>();
        if (authorization != null) {
            headers.put("Authorization", authorization);
        }
        headers.put("X-Conduit-Event", event);
        headers.put("X-Conduit-Delivery", uid);
        headers.put("X-Conduit-Timestamp", Long.toString(timestamp));
        headers.put("X-Conduit-Signature", WebhookCrypto.signature(secret, previous, timestamp, body));
        return client.post(uri, headers, body);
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

    /** 每分钟：到期、停用残留、超出积压上限的收尾，刷新指标；每天删除过期记录。 */
    void clean() {
        Instant instant = clock.instant();
        if (lastClean != null && instant.isBefore(lastClean.plus(CLEAN_INTERVAL))) {
            return;
        }
        lastClean = instant;
        OffsetDateTime now = now();
        int expired = system(() -> mapper.expire(now, now));
        int disabled = system(() -> mapper.abandonDisabled(now));
        int trimmed = system(() -> mapper.trimBacklog(BACKLOG_CAP, now, now.minus(LEASE)));
        int purged = 0;
        if (lastPurge == null || !instant.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
            int n;
            do {
                n = system(() -> mapper.purge(now.minus(props.retention()), PURGE_BATCH));
                purged += n;
            } while (n >= PURGE_BATCH);
            lastPurge = instant;
        }
        pending.set(system(mapper::pendingCount));
        abnormal.set(system(mapper::abnormalCount));
        if (expired + disabled + trimmed + purged > 0) {
            log.info("Webhook deliveries cleaned: expired={} disabled={} backlog={} purged={}", expired, disabled, trimmed, purged);
        }
    }

    /** 数据库时间精度为微秒：令牌比对要求写入值与读回值相等。 */
    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private static <T> T system(Supplier<T> action) {
        return TenantContext.callAsSystemQuietly(PURPOSE, action);
    }

    /** 本实例正在处理的推送（测试观察）。 */
    Set<Long> running() {
        return Set.copyOf(running.keySet());
    }
}
