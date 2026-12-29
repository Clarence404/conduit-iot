package dev.conduit.common.bus;

import dev.conduit.common.redis.LuaScripts;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

/**
 * 清理 Redis Stream 消费组中不再使用的消费者（V0.8-D）。server 与 transport 每次重启都换新的消费者名，旧的留在组里：
 * 测试机一条流上曾累积 264 个。
 */
public final class StreamConsumers {

    private static final RedisScript<Long> DELETE_IDLE =
            LuaScripts.load("redis/stream-delete-idle-consumers.lua", Long.class);

    private StreamConsumers() {
    }

    /**
     * 删除该流全部消费组中「没有未确认消息、且超过 minIdle 没有任何读取」的消费者。
     * 判断与删除在同一段脚本里：XGROUP DELCONSUMER 会连同未确认消息一起删，分两步做可能丢消息。
     * 被误删的活跃消费者下次读取时由 Redis 自动重建，没有影响。
     *
     * @return 删除的个数；流不存在时为 0
     */
    public static long deleteIdle(StringRedisTemplate redis, String streamKey, Duration minIdle) {
        Long deleted = redis.execute(DELETE_IDLE, List.of(streamKey), Long.toString(minIdle.toMillis()));
        return deleted == null ? 0 : deleted;
    }
}
