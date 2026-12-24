package dev.conduit.server.apikey;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 调用审计的写入与保留清理（V0.7-A spec 第 8 节）：守护线程 {@code api-audit-writer}（SmartLifecycle）每
 * {@code flush-interval} 或队列攒满 {@code batch-size} 时批量插入；启动后首轮及之后每 24 小时删除超过
 * {@code retention} 的记录。
 * <p>与密钥校验同属认证 / 审计例外：直接用 {@link JdbcTemplate}（租户密钥的记录显式写 {@code tenant_id}，平台密钥的记录写 {@code platform_api_call_log}），不经租户拦截器、
 * 不进入任何租户上下文或系统模式。插入带 {@code where exists}，密钥刚随用户删除时只跳过那一行。
 * <p>停止时排空队列，最多 5 秒；阶段早于 Web 服务器启动、晚于它停止，停机期间处理中的请求也能记下。
 */
@Component
public class ApiAuditWriter implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ApiAuditWriter.class);

    private static final String INSERT = """
            insert into api_call_log(tenant_id, api_key_id, method, path, status, duration_ms, client_ip, called_at)
            select ?,?,?,?,?,?,?,? where exists (select 1 from api_key where id = ?)
            """;
    private static final String INSERT_PLATFORM = """
            insert into platform_api_call_log(api_key_id, method, path, status, duration_ms, client_ip, called_at)
            select ?,?,?,?,?,?,? where exists (select 1 from platform_api_key where id = ?)
            """;
    private static final String PURGE = """
            delete from api_call_log where id in (select id from api_call_log where called_at < ? limit 5000)
            """;
    private static final String PURGE_PLATFORM = """
            delete from platform_api_call_log
            where id in (select id from platform_api_call_log where called_at < ? limit 5000)
            """;
    /** 清理每批删除的行数（与 {@code PURGE} 中的 limit 一致）。 */
    private static final int PURGE_BATCH = 5000;
    /** 写库失败后的重试次数与间隔。 */
    private static final int RETRIES = 3;
    private static final long RETRY_MILLIS = 1000;
    private static final Duration PURGE_INTERVAL = Duration.ofDays(1);
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(5);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ApiAuditQueue queue;
    private final ApiKeyProperties.Audit config;
    private final Clock clock;
    private final ThrottledWarn warn;

    /** 后台线程；只在持有本对象监视器时读写。 */
    private Thread worker;
    private volatile boolean running;
    /** 停止排空的截止时刻（{@code System.nanoTime}），只在 running 为 false 后有意义。 */
    private volatile long drainDeadline;
    /** 上次清理成功的时刻；只由后台线程读写。 */
    private Instant lastPurge;

    public ApiAuditWriter(JdbcTemplate jdbc, PlatformTransactionManager txManager, ApiAuditQueue queue,
                          ApiKeyProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
        this.queue = queue;
        this.config = properties.audit();
        this.clock = clock;
        this.warn = new ThrottledWarn(clock);
    }

    /** 启动后台线程（守护线程）。幂等。 */
    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        lastPurge = null;
        worker = new Thread(this::loop, "api-audit-writer");
        worker.setDaemon(true);
        worker.start();
    }

    /** 停止后台线程：唤醒后由它排空队列（最多 5 秒）；超时仍未结束则中断。 */
    @Override
    public void stop() {
        Thread t;
        synchronized (this) {
            drainDeadline = System.nanoTime() + DRAIN_TIMEOUT.toNanos();
            running = false;
            t = worker;
            worker = null;
        }
        if (t == null) {
            return;
        }
        queue.wake();
        try {
            t.join(DRAIN_TIMEOUT.toMillis() + 500);
            if (t.isAlive()) {
                t.interrupt();
                log.warn("API call audit drain timed out: remaining={}", queue.size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        // Web 服务器的优雅停机与停止在 DEFAULT_PHASE - 1024 / - 2048，本组件要在它们之后停
        return SmartLifecycle.DEFAULT_PHASE - 4096;
    }

    private void loop() {
        while (running) {
            try {
                purgeIfDue();
                queue.awaitBatch(config.flushInterval().toNanos());
                flush();
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                if (warn.tryAcquire("loop")) {
                    log.warn("API call audit round failed, will retry", t);
                }
            }
        }
        while (queue.size() > 0 && System.nanoTime() < drainDeadline) {
            flush();
        }
    }

    /** 到时间则清理；失败记 WARN，下一轮再试，不影响写入。 */
    private void purgeIfDue() {
        Instant now = clock.instant();
        if (lastPurge != null && now.isBefore(lastPurge.plus(PURGE_INTERVAL))) {
            return;
        }
        try {
            purgeExpired();
            lastPurge = now;
        } catch (RuntimeException e) {
            if (warn.tryAcquire("purge")) {
                log.warn("API call log purge failed: error={}", e.getClass().getSimpleName());
            }
        }
    }

    /**
     * 取至多 {@code batch-size} 条写库（一个事务）。失败整批重试 3 次（间隔 1 秒），仍失败则丢弃并计数，不抛异常。
     *
     * @return 写入的条数（密钥已删除的行不计）
     */
    public int flush() {
        List<ApiCallRecord> batch = queue.drain(config.batchSize());
        if (batch.isEmpty()) {
            return 0;
        }
        List<Object[]> args = batch.stream().filter(r -> r.tenantId() != null).map(r -> new Object[]{r.tenantId(), r.apiKeyId(), r.method(), r.path(),
                r.status(), r.durationMs(), r.clientIp(), Timestamp.from(r.calledAt()), r.apiKeyId()}).toList();
        List<Object[]> platformArgs = batch.stream().filter(r -> r.tenantId() == null).map(r -> new Object[]{
                r.apiKeyId(), r.method(), r.path(), r.status(), r.durationMs(), r.clientIp(),
                Timestamp.from(r.calledAt()), r.apiKeyId()}).toList();
        for (int attempt = 0; ; attempt++) {
            try {
                // 两类密钥的记录在同一事务写入：重试时不会有一半重复
                Integer written = tx.execute(status -> insert(INSERT, args) + insert(INSERT_PLATFORM, platformArgs));
                return written == null ? 0 : written;
            } catch (RuntimeException e) {
                if (attempt >= RETRIES || !pause()) {
                    queue.drop(batch.size(), e.getClass().getSimpleName());
                    return 0;
                }
            }
        }
    }

    /** 批量插入并返回写入行数；没有记录时不发 SQL。 */
    private int insert(String sql, List<Object[]> args) {
        int written = 0;
        for (int c : args.isEmpty() ? new int[0] : jdbc.batchUpdate(sql, args)) {
            // 驱动不回报行数时（SUCCESS_NO_INFO，负数）按已写入计
            written += c < 0 ? 1 : c;
        }
        return written;
    }

    /** 重试前等 1 秒；被中断时返回 false（放弃重试）。 */
    private static boolean pause() {
        try {
            Thread.sleep(RETRY_MILLIS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 删除超过保留期的调用记录，每批 5000 行直到删完；有删除时一行 INFO。
     *
     * @return 删除的总行数
     */
    public int purgeExpired() {
        Timestamp cutoff = Timestamp.from(clock.instant().minus(config.retention()));
        int total = purge(PURGE, cutoff) + purge(PURGE_PLATFORM, cutoff);
        if (total > 0) {
            log.info("API call logs purged: {}", total);
        }
        return total;
    }

    /** 按批删除直到删完，返回删除行数。 */
    private int purge(String sql, Timestamp cutoff) {
        int total = 0;
        int n;
        do {
            n = jdbc.update(sql, cutoff);
            total += n;
        } while (n >= PURGE_BATCH);
        return total;
    }
}
