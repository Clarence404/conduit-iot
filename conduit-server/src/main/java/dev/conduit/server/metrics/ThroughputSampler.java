package dev.conduit.server.metrics;

import dev.conduit.server.config.LuaScripts;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 吞吐速率采样器：Micrometer 计数器只有「自进程启动以来的累计值」，算不出速率，
 * 因此本类每 {@link #INTERVAL_SECONDS} 秒把累计值抄一份，用首尾两次采样的差值除以间隔得到速率。
 *
 * <p>语义（与全局遥测约定一致：null 表示没有数据，0 表示真实的零）：
 * <ul>
 *   <li>速率为**最近约 60 秒的平均值**，不是瞬时值；采样不足两次（进程刚启动）时速率为 {@code null}，
 *       不得当成 0——那会把「还不知道」说成「确实没有流量」。</li>
 *   <li>口径为**全部存活实例合计；Redis 不可用时为本进程**。每次采样后把本实例的
 *       {tps, ingestTotal, deadTotal, peakTps, at} 写入 Redis hash {@code conduit:throughput:inst:{instanceId}}
 *       （30 秒过期，实例宕机后自然退出合计），再 SCAN 读取全部实例求和；{@link #snapshot()} 只读采样时缓存的结果。
 *       所有实例速率均未知时合计也是 null；只要有一个实例已知，未知的实例按缺席处理而不是 0。</li>
 *   <li>累计值是各存活实例**本进程启动以来**之和：实例重启或下线后，它的累计从合计里消失，合计可能回落；
 *       需要跨重启的口径请看 Prometheus。</li>
 *   <li>峰值是集群合计速率的历史最高值，存 Redis {@code conduit:throughput:peak}，用 Lua「大于才写」更新，
 *       每次采样续期 24 小时：只要集群里还有 server 在运行就一直保留，整个集群停机超过 24 小时才归零
 *       （此前是单进程重启即归零，现在跨单实例重启保留）。</li>
 *   <li>Redis 任何一步出错都退回本进程口径（原有逻辑），WARN 日志每 10 分钟最多一条。</li>
 * </ul>
 *
 * <p>自带一个守护线程定时采样，不启用全局 {@code @EnableScheduling}，避免给整个应用引入调度线程池。
 */
@Component
public class ThroughputSampler {

    /** 采样间隔（秒）。 */
    static final int INTERVAL_SECONDS = 5;

    /** 环形缓冲长度：13 次 × 5 秒，首尾相差 60 秒，正好覆盖 1 分钟窗口。 */
    static final int SAMPLES = 13;

    /** 各实例明细的键前缀；后接 instanceId。 */
    static final String INSTANCE_KEY_PREFIX = "conduit:throughput:inst:";

    /** 集群峰值的键。 */
    static final String PEAK_KEY = "conduit:throughput:peak";

    /** 实例明细过期时间：6 个采样间隔，宕机的实例最迟 30 秒后退出合计。 */
    static final long INSTANCE_TTL_SECONDS = 30;

    /** 峰值过期时间（秒），每次采样续期。 */
    static final long PEAK_TTL_SECONDS = 24 * 3600;

    /** Redis 故障 WARN 的最小间隔（毫秒）。 */
    private static final long WARN_INTERVAL_MILLIS = 10 * 60 * 1000L;

    private static final Logger log = LoggerFactory.getLogger(ThroughputSampler.class);

    private static final RedisScript<String> PEAK_SCRIPT = LuaScripts.load("redis/throughput-peak.lua", String.class);

    private final MeterRegistry meters;
    private final LongSupplier clock;
    /** 为 null 时只用本进程口径（单元测试）。 */
    private final StringRedisTemplate redis;
    private final String instanceId;

    /** 最近一次成功汇总的集群结果；null 表示尚无或 Redis 出错，此时 snapshot 用本进程口径。 */
    private volatile ThroughputView cluster;
    /** 上一次记 Redis 故障 WARN 的时刻；0 表示还没记过。 */
    private long lastWarnAt;

    /** 环形缓冲：三个并行数组分别存采样时刻（毫秒）、累计入库条数、累计死信条数。 */
    private final long[] atMillis = new long[SAMPLES];
    private final long[] ingested = new long[SAMPLES];
    private final long[] dead = new long[SAMPLES];
    /** 已写入的采样次数；小于 SAMPLES 时缓冲尚未填满。 */
    private int count;
    /** 下一次写入的位置。 */
    private int next;
    /** 本进程启动以来算出过的最高速率；还没算出过任何速率时为 null。 */
    private Double peakTps;

    private ScheduledExecutorService timer;

    /**
     * 生产构造器。**必须标注 {@code @Autowired}**：本类有多个构造器，不指定时 Spring 会去找
     * 默认构造器并在启动时失败（2026-10-29 实测服务崩溃重启循环，
     * 因为单元测试不启动 Spring 上下文、而集成测试需要 Docker 当时未运行，所以没能挡住）。
     */
    @Autowired
    public ThroughputSampler(MeterRegistry meters, StringRedisTemplate redis) {
        this(meters, System::currentTimeMillis, redis, defaultInstanceId());
    }

    /** 测试用：注入可控时钟、不接 Redis（纯本进程口径），可直接调用 {@link #sample()} 而不依赖定时线程。 */
    ThroughputSampler(MeterRegistry meters, LongSupplier clock) {
        this(meters, clock, null, "local");
    }

    /** 测试用：可控时钟 + 指定 Redis 与实例标识（多个采样器共存时便于断言）。 */
    ThroughputSampler(MeterRegistry meters, LongSupplier clock, StringRedisTemplate redis, String instanceId) {
        this.meters = meters;
        this.clock = clock;
        this.redis = redis;
        this.instanceId = instanceId;
    }

    /** 本进程的实例标识 {@code <主机名>-<pid>-<随机 8 位>}：重启后不同，旧明细靠 30 秒过期退出。 */
    static String defaultInstanceId() {
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            host = System.getenv("COMPUTERNAME");
        }
        if (host == null || host.isBlank()) {
            try {
                host = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                host = "unknown";
            }
        }
        String alphabet = "0123456789abcdefghijklmnopqrstuvwxyz";
        StringBuilder suffix = new StringBuilder(8);
        for (int i = 0; i < 8; i++) {
            suffix.append(alphabet.charAt(ThreadLocalRandom.current().nextInt(alphabet.length())));
        }
        return host + "-" + ProcessHandle.current().pid() + "-" + suffix;
    }

    /** 启动定时采样线程（守护线程，不阻止 JVM 退出）。 */
    @PostConstruct
    public void start() {
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "throughput-sampler");
            t.setDaemon(true);
            return t;
        });
        timer.scheduleAtFixedRate(this::sampleQuietly, 0, INTERVAL_SECONDS, TimeUnit.SECONDS);
        log.debug("Throughput sampler started: interval={}s window={}s", INTERVAL_SECONDS,
                INTERVAL_SECONDS * (SAMPLES - 1));
    }

    /** 停止采样线程。 */
    @PreDestroy
    public void stop() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    /** 定时线程的入口：采样失败只记日志，绝不能让异常终止定时任务。 */
    private void sampleQuietly() {
        try {
            sample();
        } catch (RuntimeException e) {
            log.warn("Throughput sampling failed: {}", e.toString());
        }
    }

    /**
     * 抄录一次当前累计值，然后（有 Redis 时）发布本实例明细并汇总全集群。
     * Redis 往返在锁外进行，避免 Redis 变慢时阻塞 {@link #snapshot()}（即总览请求）。
     */
    void sample() {
        LocalPoint p = sampleLocal();
        if (redis != null) {
            refreshCluster(p);
        }
    }

    /** 本实例一次采样的结果，用于发布到 Redis。 */
    private record LocalPoint(Double tps, long ingestTotal, long deadTotal, Double peakTps, long at) {
    }

    /** 抄录本进程累计值并更新本地环形缓冲与本地峰值。 */
    private synchronized LocalPoint sampleLocal() {
        atMillis[next] = clock.getAsLong();
        ingested[next] = total("conduit.pipeline.processed", "type", "property");
        dead[next] = total("conduit.pipeline.dead", null, null);
        next = (next + 1) % SAMPLES;
        if (count < SAMPLES) {
            count++;
        }
        Double tps = computeTps();
        if (tps != null && (peakTps == null || tps > peakTps)) {
            peakTps = tps;
        }
        int newest = (next - 1 + SAMPLES) % SAMPLES;
        return new LocalPoint(tps, ingested[newest], dead[newest], peakTps, atMillis[newest]);
    }

    /** 发布本实例明细、汇总全部实例并缓存；任何 Redis 错误都清空缓存，让 snapshot 退回本进程口径。 */
    private void refreshCluster(LocalPoint p) {
        try {
            String key = INSTANCE_KEY_PREFIX + instanceId;
            Map<String, String> fields = new HashMap<>();
            if (p.tps() != null) {
                fields.put("tps", Double.toString(p.tps()));
            }
            fields.put("ingestTotal", Long.toString(p.ingestTotal()));
            fields.put("deadTotal", Long.toString(p.deadTotal()));
            if (p.peakTps() != null) {
                fields.put("peakTps", Double.toString(p.peakTps()));
            }
            fields.put("at", Long.toString(p.at()));
            redis.delete(key); // 整体替换：tps 由有变无时不能残留旧值
            redis.opsForHash().putAll(key, fields);
            redis.expire(key, Duration.ofSeconds(INSTANCE_TTL_SECONDS));

            Double sumTps = null;
            long sumIngest = 0;
            long sumDead = 0;
            ScanOptions options = ScanOptions.scanOptions().match(INSTANCE_KEY_PREFIX + "*").count(100).build();
            try (Cursor<String> cursor = redis.scan(options)) {
                while (cursor.hasNext()) {
                    Map<Object, Object> h = redis.opsForHash().entries(cursor.next());
                    if (h.isEmpty()) {
                        continue; // 扫描与读取之间恰好过期
                    }
                    try {
                        sumIngest += Long.parseLong(String.valueOf(h.getOrDefault("ingestTotal", "0")));
                        sumDead += Long.parseLong(String.valueOf(h.getOrDefault("deadTotal", "0")));
                        Object t = h.get("tps");
                        if (t != null) {
                            sumTps = (sumTps == null ? 0d : sumTps) + Double.parseDouble(t.toString());
                        }
                    } catch (NumberFormatException e) {
                        log.debug("Skip malformed throughput entry");
                    }
                }
            }
            String peakText = redis.execute(PEAK_SCRIPT, List.of(PEAK_KEY),
                    sumTps == null ? "" : Double.toString(sumTps), Long.toString(PEAK_TTL_SECONDS));
            Double peak = peakText == null || peakText.isEmpty() ? null : Double.parseDouble(peakText);
            cluster = new ThroughputView(round(sumTps), round(peak), sumIngest, sumDead,
                    INTERVAL_SECONDS * (SAMPLES - 1));
        } catch (DataAccessException | IllegalStateException | NumberFormatException e) {
            cluster = null;
            warnRedisFailure(e);
        }
    }

    /** Redis 故障 WARN 限流：每 10 分钟最多一条。 */
    private void warnRedisFailure(Exception e) {
        long now = clock.getAsLong();
        if (lastWarnAt == 0 || now - lastWarnAt >= WARN_INTERVAL_MILLIS) {
            lastWarnAt = now;
            log.warn("全集群吞吐汇总失败，退回本进程口径: {}", e.toString());
        }
    }

    /**
     * 读取某个计数器的累计值；计数器是惰性注册的，还没被 increment 过时并不存在，
     * 此时累计值就是真实的 0（而不是「未知」）。
     *
     * @param tagKey 为 null 时合计同名计数器的所有标签维度（死信按 reason 分成了多个计数器）
     */
    private long total(String name, String tagKey, String tagValue) {
        if (tagKey == null) {
            double sum = 0;
            for (Counter c : meters.find(name).counters()) {
                sum += c.count();
            }
            return (long) sum;
        }
        Counter c = meters.find(name).tag(tagKey, tagValue).counter();
        return c == null ? 0L : (long) c.count();
    }

    /** 用环形缓冲里最旧与最新两次采样算平均速率；不足两次或时间没有推进时返回 null。 */
    private Double computeTps() {
        if (count < 2) {
            return null;
        }
        int newest = (next - 1 + SAMPLES) % SAMPLES;
        int oldest = count < SAMPLES ? 0 : next;
        long elapsed = atMillis[newest] - atMillis[oldest];
        if (elapsed <= 0) {
            return null;
        }
        double delta = ingested[newest] - ingested[oldest];
        return Math.max(0d, delta) * 1000d / elapsed;
    }

    /**
     * 当前吞吐快照：有最近一次成功的集群汇总时返回它（只读缓存，不访问 Redis），否则返回本进程口径。
     *
     * @return 快照；采样不足时 {@code ingestTps} / {@code peakTps} 为 null
     */
    public ThroughputView snapshot() {
        ThroughputView c = cluster;
        return c != null ? c : localSnapshot();
    }

    /** 本进程口径的快照（Redis 不可用或未接 Redis 时使用）。 */
    private synchronized ThroughputView localSnapshot() {
        int newest = count == 0 ? -1 : (next - 1 + SAMPLES) % SAMPLES;
        long ingestTotal = newest < 0 ? 0L : ingested[newest];
        long deadTotal = newest < 0 ? 0L : dead[newest];
        return new ThroughputView(round(computeTps()), round(peakTps), ingestTotal, deadTotal,
                INTERVAL_SECONDS * (SAMPLES - 1));
    }

    /** 速率保留一位小数；null 原样返回（未知不能变成 0）。 */
    private static Double round(Double v) {
        return v == null ? null : Math.round(v * 10d) / 10d;
    }

    /**
     * 入库吞吐快照（全部存活实例合计；Redis 不可用时为本进程口径，详见类说明）。
     *
     * @param ingestTps     最近 {@code windowSeconds} 秒的平均入库条数/秒；采样不足时为 null
     * @param peakTps       历史最高速率（集群合计，见类说明）；同上，未知为 null
     * @param ingestTotal   累计写入时序库的属性消息条数（各存活实例本进程启动以来之和）
     * @param deadTotal     累计死信条数（口径同上）
     * @param windowSeconds 速率的统计窗口长度（秒）
     */
    public record ThroughputView(Double ingestTps, Double peakTps, long ingestTotal, long deadTotal,
                                 int windowSeconds) {
    }
}
