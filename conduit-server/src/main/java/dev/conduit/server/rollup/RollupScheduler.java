package dev.conduit.server.rollup;

import dev.conduit.common.redis.LuaScripts;
import dev.conduit.server.telemetry.InfluxTime;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 小时汇总的后台线程：先算还没算的日子（从最近一天往前），再定期重算有补传的设备。
 *
 * <p>多个 server 时由拿到 Redis 锁的一个执行，锁只为避免重复劳动：两个同时算也只是把相同的结果写两遍。
 */
@Component
public class RollupScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RollupScheduler.class);
    private static final String LOCK = "conduit:rollup:lock";
    private static final Duration LOCK_TTL = Duration.ofMinutes(2);
    private static final RedisScript<Long> RENEW = LuaScripts.load("redis/lock-renew.lua", Long.class);
    private static final RedisScript<Long> RELEASE = LuaScripts.load("redis/lock-release.lua", Long.class);

    private final RollupStore store;
    private final RollupWorker worker;
    private final LateData late;
    private final RollupProperties props;
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final String owner = UUID.randomUUID().toString();
    private final AtomicInteger pendingDays = new AtomicInteger();
    private volatile Thread thread;
    private volatile boolean running;
    /** 最近一次计算失败的日子。 */
    private final Set<Long> failed = new HashSet<>();
    private long lateAt;

    RollupScheduler(RollupStore store, RollupWorker worker, LateData late, RollupProperties props, StringRedisTemplate redis, Clock clock,
                    MeterRegistry meters) {
        this.store = store;
        this.worker = worker;
        this.late = late;
        this.props = props;
        this.redis = redis;
        this.clock = clock;
        // 运维告警「RollupStale」用；关闭汇总时恒为 0
        Gauge.builder("conduit.rollup.pending.days", pendingDays, AtomicInteger::get).description("已经结束、还没有算好小时汇总的天数").register(meters);
    }

    /** 已经结束、还没有算好的天数；关闭汇总时恒为 0。 */
    public int pendingDays() {
        return pendingDays.get();
    }

    @Override
    public synchronized void start() {
        if (running || !props.enabled() || !props.executor()) {
            return;
        }
        running = true;
        thread = new Thread(this::loop, "rollup");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void stop() {
        Thread t;
        synchronized (this) {
            running = false;
            t = thread;
            thread = null;
        }
        if (t != null) {
            t.interrupt();
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private void loop() {
        while (running) {
            try {
                Thread.sleep(props.poll());
                round();
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                // 时序库或 Redis 暂时不可用：下一轮重试，曲线期间照常查原始数据
                if (running) {
                    log.warn("Hourly rollup round failed, retrying in {}: {}", props.poll(), t.toString());
                }
            }
        }
    }

    /** 一轮：算完全部缺的日子，再处理补传。 */
    void round() {
        store.refresh();
        List<Long> missing = missingDays();
        pendingDays.set(missing.size());
        boolean lateDue = clock.millis() - lateAt >= props.lateInterval().toMillis();
        if ((missing.isEmpty() && !lateDue)
                || !Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK, owner, LOCK_TTL))) {
            return;
        }
        try {
            // 上次失败的放到最后：某一天一直算不出来，不能挡住其他日子
            missing.sort(Comparator.comparing(failed::contains));
            RuntimeException error = null;
            for (long day : missing) {
                try {
                    if (!worker.day(day, this::proceed)) {
                        return;
                    }
                    failed.remove(day);
                } catch (RuntimeException e) {
                    failed.add(day);
                    if (error != null) {
                        // 连着两天失败，多半是时序库或 Redis 不可用，下一轮再来
                        throw e;
                    }
                    error = e;
                    log.warn("Hourly rollup failed for one day, trying the others first: day={} error={}",
                            InfluxTime.iso(RollupTime.dayStart(day)), e.toString());
                    continue;
                }
                error = null;
                pendingDays.set(missingDays().size());
            }
            for (long day : store.doneDays().keySet()) {
                // 轮数按开始时的登记数定死：正在持续补传的设备登记清不掉，留到下一次，不在这里反复算
                for (long left = late.count(day); left > 0; left -= props.lateDevices()) {
                    if (worker.late(day, this::proceed) < 0) {
                        return;
                    }
                }
            }
            lateAt = clock.millis();
        } finally {
            redis.execute(RELEASE, List.of(LOCK), owner);
        }
    }

    /** 保留期内已经结束、还没算好的日子，最近的在前。 */
    private List<Long> missingDays() {
        Map<Long, Long> done = store.doneDays();
        long last = RollupTime.dayOf(clock.millis() - props.grace().toMillis()) - 1;
        List<Long> missing = new ArrayList<>();
        for (long d = last; d >= store.oldestDay(); d--) {
            if (!done.containsKey(d)) {
                missing.add(d);
            }
        }
        return missing;
    }

    /** 每次查询前：停顿一下给入库让路，并确认锁还在自己手里。 */
    private boolean proceed() {
        try {
            Thread.sleep(props.pause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        Long held = redis.execute(RENEW, List.of(LOCK), owner, Long.toString(LOCK_TTL.toMillis()));
        return running && held != null && held == 1;
    }
}
