package dev.conduit.common.bus;

import dev.conduit.common.redis.LuaScripts;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * {@link BusLayoutStore} 的 Redis 实现。
 * <p>
 * 键：{@code conduit:bus:layout}（hash）、{@code conduit:bus:layout:switched:{epoch}}（set，TTL 7 天）、
 * {@code conduit:bus:layout:sealed:{prevEpoch}}（封口时刻，毫秒）、{@code conduit:transport:members}（transport 写入的存活成员 zset）。
 * 初始化、切换、清除上一布局都用 Lua 保证原子；时间一律取 Redis 服务端，避免多实例时钟差异。
 */
public class RedisBusLayoutStore implements BusLayoutStore {

    /** 布局 hash 的键。 */
    public static final String LAYOUT_KEY = "conduit:bus:layout";
    static final String SWITCHED_PREFIX = "conduit:bus:layout:switched:";
    static final String SEALED_PREFIX = "conduit:bus:layout:sealed:";
    static final String MEMBERS_KEY = "conduit:transport:members";
    static final Duration SWITCHED_TTL = Duration.ofDays(7);
    static final Duration SEALED_TTL = Duration.ofDays(30);
    static final long MEMBER_TTL_MILLIS = 15_000;

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> INIT = LuaScripts.load("redis/bus-layout-init.lua", List.class);
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> SWITCH = LuaScripts.load("redis/bus-layout-switch.lua", List.class);
    private static final RedisScript<Long> CLEAR_PREV = LuaScripts.load("redis/bus-layout-clear-prev.lua", Long.class);

    private final StringRedisTemplate redis;

    /** @param redis 字符串模板（需能执行 Lua 脚本） */
    public RedisBusLayoutStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Optional<BusLayout> read() {
        Map<Object, Object> fields = redis.opsForHash().entries(LAYOUT_KEY);
        return Optional.ofNullable(BusLayout.parse(fields));
    }

    @Override
    public BusLayout initIfAbsent(int streams, boolean upgrading) {
        if (!BusSlots.validStreamCount(streams)) {
            throw new IllegalArgumentException("流条数不合法：" + streams);
        }
        List<?> reply = redis.execute(INIT, List.of(LAYOUT_KEY), String.valueOf(streams), upgrading ? "1" : "0");
        return BusLayout.parse(toMap(reply, 0));
    }

    @Override
    public BusLayout switchTo(int newStreams) {
        List<?> reply = redis.execute(SWITCH, List.of(LAYOUT_KEY), String.valueOf(newStreams));
        if (reply == null || reply.isEmpty()) {
            throw new IllegalStateException("布局切换脚本无返回");
        }
        if ("ERR".equals(String.valueOf(reply.get(0)))) {
            throw new LayoutConflictException(String.valueOf(reply.get(1)));
        }
        return BusLayout.parse(toMap(reply, 1));
    }

    @Override
    public void markSwitched(long epoch, String instanceId) {
        String key = SWITCHED_PREFIX + epoch;
        redis.executePipelined((RedisCallback<Object>) c -> {
            c.setCommands().sAdd(raw(key), raw(instanceId));
            c.keyCommands().expire(raw(key), SWITCHED_TTL.toSeconds());
            return null;
        });
    }

    @Override
    public Set<String> switchedMembers(long epoch) {
        Set<String> members = redis.opsForSet().members(SWITCHED_PREFIX + epoch);
        return members == null ? Set.of() : members;
    }

    @Override
    public List<String> liveTransportMembers() {
        long now = redisTimeMillis();
        Set<String> members = redis.opsForZSet().rangeByScore(MEMBERS_KEY, now - MEMBER_TTL_MILLIS, Double.POSITIVE_INFINITY);
        return members == null ? List.of() : List.copyOf(members);
    }

    @Override
    public Optional<Long> sealedAt(long prevEpoch) {
        String v = redis.opsForValue().get(SEALED_PREFIX + prevEpoch);
        return v == null ? Optional.empty() : Optional.of(Long.parseLong(v));
    }

    @Override
    public void seal(long prevEpoch) {
        redis.opsForValue().setIfAbsent(SEALED_PREFIX + prevEpoch, String.valueOf(redisTimeMillis()), SEALED_TTL);
    }

    @Override
    public void clearPrev(long expectedPrevEpoch) {
        redis.execute(CLEAR_PREV, List.of(LAYOUT_KEY), String.valueOf(expectedPrevEpoch));
    }

    @Override
    public long redisTimeMillis() {
        Long t = redis.execute((RedisCallback<Long>) (RedisConnection c) -> c.serverCommands().time(TimeUnit.MILLISECONDS));
        if (t == null) {
            throw new IllegalStateException("读取 Redis 时间失败");
        }
        return t;
    }

    @Override
    public boolean exists(String key) {
        return Boolean.TRUE.equals(redis.hasKey(key));
    }

    private static byte[] raw(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 把 HGETALL 的扁平列表（从 offset 起为 字段、值 交替）转成 Map。 */
    private static Map<String, String> toMap(List<?> flat, int offset) {
        Map<String, String> map = new HashMap<>();
        if (flat == null) {
            return map;
        }
        for (int i = offset; i + 1 < flat.size(); i += 2) {
            map.put(String.valueOf(flat.get(i)), String.valueOf(flat.get(i + 1)));
        }
        return map;
    }
}
