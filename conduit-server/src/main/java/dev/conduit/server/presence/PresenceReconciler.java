package dev.conduit.server.presence;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.PublishResult;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.presence.ConnectedDevices;
import dev.conduit.common.presence.ConnectedDevices.Rounds;
import dev.conduit.common.redis.RedisHashes;
import dev.conduit.server.tenant.TenantContext;
import dev.conduit.server.tenant.system.PresenceReconcileMapper;
import dev.conduit.server.tenant.system.PresenceReconcileMapper.Candidate;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 在线状态核对（V0.8-D）：在线状态平时只靠 EMQX 的上下线通知，漏一条就一直是错的，离线告警也不会发。
 * 这里拿 transport 写的连接名单（{@link ConnectedDevices}，每 5 分钟一轮）逐台比较，连续两轮都不一致才改。
 *
 * <p>改正的方式是往上行流写一条普通的上线或下线消息，由流水线与规则运行时照常处理，因此在线状态、离线告警、事件推送
 * 一起被改正。消息的时刻取最新一轮的开始时刻再减去 {@link #CLOCK_MARGIN}：之后真正发生的上下线时刻更晚，不会被它覆盖。
 *
 * <p>多个 server 用 Redis 锁保证每轮只核对一次；写到一半失败时这一轮不重来，等下一轮。
 */
@Component
public class PresenceReconciler {

    /** 容许各主机时钟相差多少：两轮名单之前这么久就已存在的状态才拿来比较。 */
    static final long CLOCK_MARGIN = 10_000;
    /** 两轮相隔太久（中间有几轮没取到）时不核对。 */
    static final long MAX_GAP = Duration.ofMinutes(12).toMillis();
    private static final Duration LOCK_TTL = Duration.ofMinutes(30);
    private static final int PAGE = 1000;
    private static final long CHECK_SECONDS = 30;
    private static final Logger log = LoggerFactory.getLogger(PresenceReconciler.class);

    /**
     * 一轮的结果。
     *
     * @param checked 核对的设备数
     * @param online  改为在线的台数
     * @param offline 改为离线的台数
     */
    record Result(int checked, int online, int offline) {
    }

    private final ConnectedDevices connected;
    private final PresenceReconcileMapper mapper;
    private final StringRedisTemplate redis;
    private final MessageBus bus;
    private final Counter toOnline;
    private final Counter toOffline;
    private ScheduledExecutorService timer;
    private long lastRound;

    public PresenceReconciler(PresenceReconcileMapper mapper, StringRedisTemplate redis, MessageBus bus,
                              MeterRegistry meters) {
        this.connected = new ConnectedDevices(redis);
        this.mapper = mapper;
        this.redis = redis;
        this.bus = bus;
        this.toOnline = meters.counter("conduit.presence.reconciled", "to", "online");
        this.toOffline = meters.counter("conduit.presence.reconciled", "to", "offline");
    }

    /** 启动核对线程：每 30 秒看有没有新的一轮名单。 */
    @PostConstruct
    synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("presence-reconciler").daemon().factory());
        timer.scheduleWithFixedDelay(this::runQuietly, CHECK_SECONDS, CHECK_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    synchronized void stop() {
        timer.shutdownNow();
    }

    private void runQuietly() {
        try {
            runOnce();
        } catch (Throwable t) {
            log.warn("Presence reconciliation failed, will retry with the next round: {}", t.toString());
        }
    }

    /** 有没处理过的一轮且抢到锁时核对；没有可核对的返回 null。 */
    Result runOnce() {
        Rounds rounds = connected.rounds().orElse(null);
        if (rounds == null || rounds.current() == lastRound) {
            return null;
        }
        lastRound = rounds.current();
        if (rounds.current() - rounds.previous() > MAX_GAP
                || !Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(
                "conduit:mqtt:connected:reconciled:" + rounds.current(), "1", LOCK_TTL))) {
            return null;
        }
        int checked = 0;
        int online = 0;
        int offline = 0;
        long after = 0;
        while (true) {
            long from = after;
            List<Candidate> page = TenantContext.callAsSystemQuietly("presence-reconcile", () -> mapper.page(from, PAGE));
            if (page.isEmpty()) {
                break;
            }
            List<RawMessage> corrections = corrections(page, rounds);
            for (PublishResult r : corrections.isEmpty() ? List.<PublishResult>of() : bus.publish(corrections)) {
                if (!r.succeeded()) {
                    throw new IllegalStateException("Could not publish presence corrections", r.failure());
                }
            }
            for (RawMessage m : corrections) {
                if (m.type() == MessageType.PRESENCE_CONNECTED) {
                    online++;
                } else {
                    offline++;
                }
            }
            checked += page.size();
            after = page.getLast().id();
        }
        toOnline.increment(online);
        toOffline.increment(offline);
        int changed = online + offline;
        if (changed > 0) {
            log.info("Presence reconciled with the MQTT server: checked={}, set online={}, set offline={}", checked,
                    online, offline);
        }
        if (changed > 10 && changed * 20L > checked) {
            log.warn("Presence was wrong for {} of {} devices, connect/disconnect notifications may be getting lost",
                    changed, checked);
        }
        return new Result(checked, online, offline);
    }

    private List<RawMessage> corrections(List<Candidate> page, Rounds rounds) {
        List<String> keys = page.stream().map(Candidate::deviceKey).toList();
        List<String[]> states = RedisHashes.read(redis, keys.stream().map(PresenceStore::key).toList(),
                "online", "since", "lastSeen", "via");
        List<Boolean> before = connected.contains(rounds.previous(), keys);
        List<Boolean> now = connected.contains(rounds.current(), keys);
        List<RawMessage> out = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            Boolean target = decide(states.get(i), before.get(i), now.get(i), rounds.previous());
            if (target != null) {
                out.add(message(page.get(i), target, rounds.current() - CLOCK_MARGIN));
            }
        }
        return out;
    }

    /**
     * 判断一台设备要不要改正。
     *
     * @param state         在线状态的 online、since、lastSeen、via（没有记录时都为 null）
     * @param before        上一轮是否连着
     * @param now           最新一轮是否连着
     * @param previousRound 上一轮的开始时刻
     * @return true 改为在线，false 改为离线，null 不改
     */
    static Boolean decide(String[] state, boolean before, boolean now, long previousRound) {
        if (before != now) {
            return null; // 期间上线或下线过，由正常的通知处理
        }
        boolean online = "true".equals(state[0]);
        // 状态是在上一轮之后才变的：还没有两轮名单能证明它错
        if (state[1] != null && Long.parseLong(state[1]) >= previousRound - CLOCK_MARGIN) {
            return null;
        }
        if (online && !now) {
            boolean viaGateway = state[3] != null && !PresenceStore.VIA_DIRECT.equals(state[3]);
            boolean reporting = state[2] != null && Long.parseLong(state[2]) >= previousRound - CLOCK_MARGIN;
            return viaGateway || reporting ? null : Boolean.FALSE;
        }
        return !online && now ? Boolean.TRUE : null;
    }

    private static RawMessage message(Candidate c, boolean online, long at) {
        String payload = "{\"" + (online ? "connected_at" : "disconnected_at") + "\":" + at + "}";
        return new RawMessage(c.productKey(), c.deviceKey(),
                online ? MessageType.PRESENCE_CONNECTED : MessageType.PRESENCE_DISCONNECTED,
                payload.getBytes(StandardCharsets.UTF_8), at, Map.of("source", "reconcile"));
    }
}
