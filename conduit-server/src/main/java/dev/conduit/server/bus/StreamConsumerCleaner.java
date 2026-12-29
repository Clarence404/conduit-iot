package dev.conduit.server.bus;

import dev.conduit.common.bus.MessageBus;
import dev.conduit.common.bus.StreamConsumers;
import dev.conduit.common.command.DownlinkBusProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 每小时清理上行流与下行流里不再使用的消费者（V0.8-D）。server 与 transport 每次重启都换新的消费者名，旧的一直留着，
 * 会拖慢读取与监控。只删没有未确认消息、且超过 1 小时没有读取的，见 {@link StreamConsumers#deleteIdle}；
 * 旧消费者名下还有未确认消息时先不动，等认领机制接走，下一轮再删。各 server 各自执行，重复执行无害。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.pipeline", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StreamConsumerCleaner implements SmartLifecycle {

    static final Duration MIN_IDLE = Duration.ofHours(1);
    private static final long FIRST_DELAY_SECONDS = 60;
    private static final long INTERVAL_SECONDS = 3600;
    private static final Logger log = LoggerFactory.getLogger(StreamConsumerCleaner.class);

    private final MessageBus bus;
    private final DownlinkBusProperties downlink;
    private final StringRedisTemplate redis;
    private ScheduledExecutorService timer;

    public StreamConsumerCleaner(MessageBus bus, DownlinkBusProperties downlink, StringRedisTemplate redis) {
        this.bus = bus;
        this.downlink = downlink;
        this.redis = redis;
    }

    @Override
    public synchronized void start() {
        if (timer != null) {
            return;
        }
        timer = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("stream-consumer-cleaner").daemon().factory());
        timer.scheduleWithFixedDelay(this::cleanQuietly, FIRST_DELAY_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public synchronized void stop() {
        if (timer != null) {
            timer.shutdownNow();
            timer = null;
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return timer != null;
    }

    /** 任务抛异常会让定时器永久停掉，因此全部捕获，下一轮再试。 */
    private void cleanQuietly() {
        try {
            clean(MIN_IDLE);
        } catch (Throwable t) {
            log.warn("Cleaning idle stream consumers failed, will retry in an hour: {}", t.toString());
        }
    }

    /** 清理一轮，返回删除的消费者数。 */
    long clean(Duration minIdle) {
        List<String> keys = new ArrayList<>(bus.readableKeys());
        keys.add(downlink.streamKey());
        long deleted = 0;
        for (String key : keys) {
            deleted += StreamConsumers.deleteIdle(redis, key, minIdle);
        }
        if (deleted > 0) {
            log.info("Deleted {} idle consumer(s) from {} stream(s)", deleted, keys.size());
        }
        return deleted;
    }
}
