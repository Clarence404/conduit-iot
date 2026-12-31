package dev.conduit.server.presence;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.PublishResult;
import dev.conduit.common.message.MessageType;
import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.UplinkVia;
import dev.conduit.common.redis.RedisHashes;
import dev.conduit.server.bus.BusLayoutService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * HTTP 设备的离线判断（V1.1-A）：它们没有连接，超过产品设置的时间没有上报就算离线。每 30 秒取出到期的，
 * 往上行流写一条普通的下线消息，由流水线与规则运行时照常处理，离线告警与事件推送因此与 MQTT 设备相同。
 *
 * <p>设备之后又用 MQTT 连上时，在线来源已不是 http，这条下线按来源规则不生效。
 *
 * <p>入库有明显积压时整轮跳过：到期时刻是处理数据时才推后的，这时「没有上报」可能只是还没处理到。
 */
@Component
public class HttpPresenceSweeper {

    private static final long INTERVAL_SECONDS = 30;
    /** 启动后先等一会儿：停机期间排队的上报还没处理完。 */
    private static final long FIRST_DELAY_SECONDS = 90;
    /** 未处理的消息超过这么多条时不判断离线。 */
    static final double MAX_BACKLOG = 2000;
    private static final int BATCH = 1000;
    private static final Logger log = LoggerFactory.getLogger(HttpPresenceSweeper.class);

    /** 只在分值没变时移除：处理期间设备又上报了的话，新的到期时刻要留着。 */
    private static final RedisScript<Long> REMOVE = RedisScript.of("""
            local n = 0
            for i = 1, #ARGV, 2 do
                local score = redis.call('ZSCORE', KEYS[1], ARGV[i])
                if score and tonumber(score) == tonumber(ARGV[i + 1]) then
                    n = n + redis.call('ZREM', KEYS[1], ARGV[i])
                end
            end
            return n
            """, Long.class);

    private final StringRedisTemplate redis;
    private final MessageBus bus;
    private final ObjectProvider<BusLayoutService> layout;
    private final Clock clock;
    private ScheduledExecutorService timer;

    public HttpPresenceSweeper(StringRedisTemplate redis, MessageBus bus, ObjectProvider<BusLayoutService> layout,
                               Clock clock) {
        this.redis = redis;
        this.bus = bus;
        this.layout = layout;
        this.clock = clock;
    }

    @PostConstruct
    synchronized void start() {
        timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("http-presence-sweeper").daemon().factory());
        timer.scheduleWithFixedDelay(this::runQuietly, FIRST_DELAY_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    synchronized void stop() {
        timer.shutdownNow();
    }

    private void runQuietly() {
        try {
            BusLayoutService service = layout.getIfAvailable();
            if (service != null && service.backlog() > MAX_BACKLOG) {
                log.debug("Skipping the HTTP presence check while the pipeline is behind");
                return;
            }
            // 多个 server 每轮只要一个做；重复做也无害，只是多写几条不生效的下线
            if (Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(PresenceStore.HTTP_DEADLINES + ":lock", "1",
                    Duration.ofSeconds(INTERVAL_SECONDS - 5)))) {
                sweep();
            }
        } catch (Throwable t) {
            log.warn("Checking HTTP devices for missed reports failed, will retry: {}", t.toString());
        }
    }

    /** 处理全部到期的设备，返回写出下线的台数。 */
    int sweep() {
        int offline = 0;
        while (true) {
            Set<ZSetOperations.TypedTuple<String>> due = redis.opsForZSet().rangeByScoreWithScores(
                    PresenceStore.HTTP_DEADLINES, 0, clock.millis(), 0, BATCH);
            if (due == null || due.isEmpty()) {
                break;
            }
            List<ZSetOperations.TypedTuple<String>> rows = List.copyOf(due);
            List<String[]> states = RedisHashes.read(redis,
                    rows.stream().map(r -> PresenceStore.key(r.getValue())).toList(), "online", "via");
            List<RawMessage> messages = new ArrayList<>();
            List<String> handled = new ArrayList<>(rows.size() * 2);
            for (int i = 0; i < rows.size(); i++) {
                long at = rows.get(i).getScore().longValue();
                handled.add(rows.get(i).getValue());
                handled.add(Long.toString(at));
                if ("true".equals(states.get(i)[0]) && UplinkVia.isConnectionless(states.get(i)[1])) {
                    messages.add(offline(rows.get(i).getValue(), at, states.get(i)[1]));
                }
            }
            // 先写消息再移除：中途退出时下次重来，重复的下线不生效
            if (!messages.isEmpty()) {
                for (PublishResult r : bus.publish(messages)) {
                    if (!r.succeeded()) {
                        throw new IllegalStateException("Could not publish offline messages", r.failure());
                    }
                }
            }
            redis.execute(REMOVE, List.of(PresenceStore.HTTP_DEADLINES), handled.toArray());
            offline += messages.size();
            if (rows.size() < BATCH) {
                break;
            }
        }
        if (offline > 0) {
            log.info("{} HTTP/CoAP device(s) went offline: no report within the configured time", offline);
        }
        return offline;
    }

    private static RawMessage offline(String deviceKey, long at, String via) {
        return new RawMessage(null, deviceKey, MessageType.PRESENCE_DISCONNECTED,
                ("{\"disconnected_at\":" + at + "}").getBytes(StandardCharsets.UTF_8), at,
                Map.of(UplinkVia.ATTRIBUTE, via, "source", "http-timeout"));
    }
}
