package dev.conduit.common.bus;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.IntegerOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.RedisPipelineException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisConnectionUtils.RedisConnectionProxy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Redis 复制确认（WAIT）的小工具，上行总线与下行总线共用。
 * 约定：{@code required <= 0} 时完全不发 WAIT；WAIT 必须发在写命令之后的同一条连接 / 同一个 pipeline 里，
 * 它等待的是「本连接之前的写」被从库确认。
 */
public final class ReplicaAck {

    private ReplicaAck() {
    }

    /** 在给定连接（或 pipeline）上发 WAIT；pipeline 模式下返回 null，结果在 pipeline 结果列表末尾。 */
    public static Object sendWait(RedisConnection c, int required, Duration timeout) {
        byte[] n = bytes(Integer.toString(required));
        byte[] ms = bytes(Long.toString(Math.max(1, timeout.toMillis())));
        // Spring 的通用 execute(String, byte[]...) 解不了整数应答（会抛 RedisSystemException），
        // 必须给 Lettuce 一个 IntegerOutput 做类型提示；模板传给回调的连接是代理，先取出底层 LettuceConnection。
        RedisConnection target = unwrap(c);
        if (target instanceof LettuceConnection lettuce) {
            return lettuce.execute("WAIT", new IntegerOutput<>(ByteArrayCodec.INSTANCE), n, ms);
        }
        return c.execute("WAIT", n, ms);
    }

    /**
     * 单条 XADD + WAIT：必须走 pipeline（专用连接），不能用普通 execute。
     * 普通 execute 在默认的共享原生连接上发命令，WAIT 会阻塞该复用连接，同 JVM 内所有其他 Redis 命令排队等它。
     * 返回新条目 id；Redis 未返回 id 或确认数不足时抛 IllegalStateException（后者消息已写入主库）。
     *
     * @param key      流 key
     * @param fields   条目字段
     * @param maxLen   近似裁剪长度
     * @param required 要求的从库确认数，须大于 0
     */
    public static String xaddAndWait(StringRedisTemplate redis, String key, Map<byte[], byte[]> fields,
                                     long maxLen, int required, Duration timeout) {
        List<Object> raw;
        try {
            raw = redis.executePipelined((RedisCallback<Object>) c -> {
                c.streamCommands().xAdd(StreamRecords.rawBytes(fields).withStreamKey(bytes(key)),
                        XAddOptions.maxlen(maxLen).approximateTrimming(true));
                sendWait(c, required, timeout);
                return null;
            });
        } catch (RedisPipelineException e) {
            raw = e.getPipelineResult();
        }
        if (raw == null || raw.isEmpty() || !(raw.get(0) instanceof RecordId id)) {
            throw new IllegalStateException("XADD returned no id for " + key);
        }
        long acked = toCount(raw.size() > 1 ? raw.get(1) : null);
        if (acked < required) {
            throw insufficient(acked, required);
        }
        return id.getValue();
    }

    /** 剥掉模板加的两层包装（作用域代理、StringRedisConnection 装饰器），拿到底层连接。 */
    private static RedisConnection unwrap(RedisConnection c) {
        RedisConnection current = c;
        for (int i = 0; i < 5; i++) {
            if (current instanceof RedisConnectionProxy p) {
                current = p.getTargetConnection();
            } else if (current instanceof DecoratedRedisConnection d) {
                current = d.getDelegate();
            } else {
                break;
            }
        }
        return current;
    }

    /** 把 WAIT 的应答转成确认数；应答不是整数（含异常对象）时返回 -1，调用方按失败处理。 */
    public static long toCount(Object reply) {
        if (reply instanceof Number n) {
            return n.longValue();
        }
        if (reply instanceof byte[] b) {
            try {
                return Long.parseLong(new String(b, StandardCharsets.UTF_8));
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }

    /** 确认不足时的统一异常，信息形如 {@code replica ack 0/1}。 */
    public static IllegalStateException insufficient(long acked, int required) {
        return new IllegalStateException("replica ack " + Math.max(acked, 0) + "/" + required);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
