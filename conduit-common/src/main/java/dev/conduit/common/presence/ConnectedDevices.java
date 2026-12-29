package dev.conduit.common.presence;

import dev.conduit.common.redis.LuaScripts;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * MQTT 服务器上「此刻连着哪些设备」的名单，存 Redis（V0.8-D）：transport 定期写，server 拿它核对在线状态。
 * 保留最近两轮：设备要连续两轮都与在线状态不一致才改，正在重连的设备不会被改错。
 *
 * <p>每轮的 Key 写完整之后才登记为「最新一轮」，读的一方不会看到写了一半的名单。
 */
public class ConnectedDevices {

    /** 登记最近两轮的开始时刻（字段 current / previous）。 */
    static final String ROUNDS = "conduit:mqtt:connected";
    /** 名单与登记的保留时长：transport 停掉后过期，server 不再核对。 */
    static final Duration TTL = Duration.ofMinutes(20);
    private static final int BATCH = 1000;
    private static final RedisScript<Long> PROMOTE = LuaScripts.load("redis/connected-promote.lua", Long.class);

    private final StringRedisTemplate redis;

    /**
     * 最近两轮名单的开始时刻（毫秒）。
     *
     * @param previous 上一轮
     * @param current  最新一轮
     */
    public record Rounds(long previous, long current) {
    }

    public ConnectedDevices(StringRedisTemplate redis) {
        this.redis = redis;
    }

    private static String key(long round) {
        return ROUNDS + ":" + round;
    }

    /**
     * 写入一轮完整的名单并登记。
     *
     * @param startedAt 开始读取的时刻（毫秒），也是这一轮的标识
     * @param minGap    与上一轮的最短间隔；太近时（持有者刚换）不登记，返回 false
     */
    public boolean publish(long startedAt, List<String> deviceKeys, Duration minGap) {
        String key = key(startedAt);
        List<Object> replies = redis.executePipelined((RedisCallback<Object>) c -> {
            byte[] raw = bytes(key);
            for (int from = 0; from < deviceKeys.size(); from += BATCH) {
                c.setCommands().sAdd(raw, deviceKeys.subList(from, Math.min(from + BATCH, deviceKeys.size())).stream()
                        .map(ConnectedDevices::bytes).toArray(byte[][]::new));
            }
            c.keyCommands().expire(raw, TTL.toSeconds());
            return null;
        });
        for (Object reply : replies) {
            if (reply instanceof DataAccessException e) {
                throw e;
            }
        }
        Long promoted = redis.execute(PROMOTE, List.of(ROUNDS), Long.toString(startedAt),
                Long.toString(minGap.toMillis()), Long.toString(TTL.toMillis()));
        return promoted != null && promoted == 1;
    }

    /** 最近两轮；还没有两轮时为空。 */
    public Optional<Rounds> rounds() {
        List<Object> v = redis.opsForHash().multiGet(ROUNDS, List.of("previous", "current"));
        if (v.get(0) == null || v.get(1) == null) {
            return Optional.empty();
        }
        return Optional.of(new Rounds(Long.parseLong(v.get(0).toString()), Long.parseLong(v.get(1).toString())));
    }

    /** 这些设备在某一轮里是否连着，与入参一一对应。 */
    public List<Boolean> contains(long round, List<String> deviceKeys) {
        List<Boolean> found = new ArrayList<>(deviceKeys.size());
        for (int from = 0; from < deviceKeys.size(); from += BATCH) {
            List<String> batch = deviceKeys.subList(from, Math.min(from + BATCH, deviceKeys.size()));
            var members = redis.opsForSet().isMember(key(round), batch.toArray());
            batch.forEach(k -> found.add(Boolean.TRUE.equals(members.get(k))));
        }
        return found;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
