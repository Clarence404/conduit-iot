package dev.conduit.server.device;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStringCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.stereotype.Component;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 设备身份的 Redis 缓存（conduit:auth:v2:{deviceKey}，TTL 5 分钟）。MQTT 鉴权与流水线按 deviceKey 高频查询身份，用它减轻 PostgreSQL 压力。
 * 设备状态变更、重置密钥、删除时由 DeviceService 主动 evict；读取失败时降级由 DeviceIdentityLookup 处理。
 * <p>V0.4-B 起条目只含密钥校验值（见 {@link DeviceIdentity}），并换用新键名 {@code conduit:auth:v2:}：
 * 滚动升级期间旧版 server 仍读写旧键 {@code conduit:auth:{deviceKey}}（含哈希的旧格式），新旧两种格式不落在同一个键上，
 * 旧实例不会读到没有哈希的新条目而鉴权出错，新旧实例也不会互相删改对方的条目。新版清缓存时两个键一并删除，
 * 使旧实例同样立即回源；但旧实例清缓存只删旧键，混跑窗口内新实例的缓存最长可能过时一个 TTL。
 * 新键里若出现没有 secretVerifier 的旧格式内容，记 DEBUG、删除并按未命中处理。
 */
@Component
public class DeviceIdentityCache {

    private static final Logger log = LoggerFactory.getLogger(DeviceIdentityCache.class);

    static final Duration TTL = Duration.ofMinutes(5);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public DeviceIdentityCache(StringRedisTemplate redis, ObjectMapper objectMapper) {
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    /**
     * 身份缓存的 Redis 键（V0.4-B 起的新格式）。所有读写都经此方法构造。
     */
    public static String key(String deviceKey) {
        return "conduit:auth:v2:" + deviceKey;
    }

    /**
     * V0.4-B 之前的旧键（含哈希的旧格式，滚动升级期间旧版 server 仍在使用）。新版只在清缓存时一并删除，从不读写。
     * deviceKey 不含冒号，旧键与新键不会重名。
     */
    public static String legacyKey(String deviceKey) {
        return "conduit:auth:" + deviceKey;
    }

    /**
     * 读缓存；未命中返回 empty。缓存内容损坏时记录告警、删除该条并按未命中处理；没有校验值的旧格式条目记 DEBUG、
     * 删除并按未命中处理。Redis 异常（DataAccessException）原样抛出。
     */
    public Optional<DeviceIdentity> get(String deviceKey) {
        String json = redis.opsForValue().get(key(deviceKey));
        if (json == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(parse(deviceKey, json));
    }

    /**
     * 解析一条缓存；损坏或旧格式（没有 secretVerifier）的条目删除并返回 null。日志只记 deviceKey，不记条目内容。
     */
    private DeviceIdentity parse(String deviceKey, String json) {
        DeviceIdentity identity;
        try {
            identity = objectMapper.readValue(json, DeviceIdentity.class);
        } catch (JsonProcessingException e) {
            log.warn("Corrupt identity cache entry for {}, evicting: {}", deviceKey, e.getOriginalMessage());
            evict(deviceKey);
            return null;
        }
        if (identity.secretVerifier() == null) {
            log.debug("Legacy identity cache entry without verifier for {}, evicting", deviceKey);
            evict(deviceKey);
            return null;
        }
        return identity;
    }

    /**
     * 批量读取设备身份缓存，一次 MGET（流水线按批查身份，避免每条消息一次往返）。入参去重；入参为空不访问 Redis。
     * 只返回命中的部分，未命中的 deviceKey 不出现在结果中；内容损坏或旧格式的条目与 {@link #get} 一样删除并按未命中处理。
     * Redis 异常（DataAccessException）原样抛出。
     */
    public Map<String, DeviceIdentity> getAll(Collection<String> deviceKeys) {
        if (deviceKeys.isEmpty()) {
            return Map.of();
        }
        List<String> unique = List.copyOf(new LinkedHashSet<>(deviceKeys));
        List<String> values = redis.opsForValue().multiGet(unique.stream().map(DeviceIdentityCache::key).toList());
        Map<String, DeviceIdentity> result = new HashMap<>();
        if (values == null) {
            return result;
        }
        for (int i = 0; i < unique.size(); i++) {
            String json = values.get(i);
            if (json == null) {
                continue;
            }
            DeviceIdentity identity = parse(unique.get(i), json);
            if (identity != null) {
                result.put(unique.get(i), identity);
            }
        }
        return result;
    }

    /**
     * 写入缓存并设置 5 分钟 TTL。
     */
    public void put(DeviceIdentity identity) {
        try {
            redis.opsForValue().set(key(identity.deviceKey()), objectMapper.writeValueAsString(identity), TTL);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * 批量写入缓存，每条都设 5 分钟 TTL，一次 pipeline 提交（流水线批量回源后回填用）。空集合不发命令。
     *
     * @throws org.springframework.dao.DataAccessException Redis 不可用
     */
    public void putAll(Collection<DeviceIdentity> identities) {
        if (identities.isEmpty()) {
            return;
        }
        Map<String, String> values = new HashMap<>();
        for (DeviceIdentity identity : identities) {
            try {
                values.put(key(identity.deviceKey()), objectMapper.writeValueAsString(identity));
            } catch (JsonProcessingException e) {
                throw new UncheckedIOException(e);
            }
        }
        redis.executePipelined((RedisCallback<Object>) connection -> {
            for (Map.Entry<String, String> e : values.entrySet()) {
                connection.stringCommands().set(e.getKey().getBytes(StandardCharsets.UTF_8),
                        e.getValue().getBytes(StandardCharsets.UTF_8),
                        Expiration.from(TTL), RedisStringCommands.SetOption.upsert());
            }
            return null;
        });
    }

    /**
     * 删除缓存项（新键与旧键一并删除），使下次查询重新读库，滚动升级期间的旧版实例也随之回源。
     */
    public void evict(String deviceKey) {
        redis.delete(List.of(key(deviceKey), legacyKey(deviceKey)));
    }

    /**
     * 批量删除缓存项（租户停用/启用时清除该租户全部设备的身份，使鉴权立即按新状态判断）；空集合不访问 Redis。
     * Redis 异常（DataAccessException）原样抛出，由调用方决定是否忽略。
     */
    public void evictAll(Collection<String> deviceKeys) {
        if (deviceKeys.isEmpty()) {
            return;
        }
        List<String> keys = new ArrayList<>(deviceKeys.size() * 2);
        for (String deviceKey : deviceKeys) {
            keys.add(key(deviceKey));
            keys.add(legacyKey(deviceKey));
        }
        redis.delete(keys);
    }
}
