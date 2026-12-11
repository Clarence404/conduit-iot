package dev.conduit.common.bus;

import io.lettuce.core.RedisFuture;
import io.lettuce.core.XAddArgs;
import io.lettuce.core.cluster.api.async.RedisClusterAsyncCommands;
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
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisConnectionUtils.RedisConnectionProxy;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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

    /**
     * 在一条专用连接上流水线提交多条 XADD（可写不同的流），需要时在末尾追加 WAIT，逐条返回结果。
     * <p>
     * 返回列表与 keys 等长（required &gt; 0 时多一项 WAIT 应答）：成功为条目 id（String），失败为该条的异常；
     * WAIT 一项为确认数（Long）或异常。
     * <p>
     * 为什么不用 Spring 的 executePipelined 结果：实测（Spring Data Redis 3.5 + Lettuce 6.6）管道里任一命令出错时，
     * {@code LettuceConnection.closePipeline} 会整体抛出不带逐条结果的 RedisPipelineException，已成功条目的 id 全部丢失，
     * 上游只能整批重投、把成功的条目重复写入。这里改为在 Spring 打开的管道连接（专用连接，不占共享连接，WAIT 不阻塞他人）上
     * 直接用 Lettuce 异步命令发出，逐个等待各自的 future。
     *
     * @param keys        每条的流键
     * @param bodies      每条的字段
     * @param maxLen      近似裁剪长度（本批各流相同）
     * @param required    要求的从库确认数；0 表示不发 WAIT
     * @param waitTimeout WAIT 的最长等待
     * @throws IllegalStateException 底层不是 Lettuce 连接
     */
    public static List<Object> xaddAll(StringRedisTemplate redis, List<String> keys, List<Map<byte[], byte[]>> bodies,
                                       long maxLen, int required, Duration waitTimeout) {
        long awaitMillis = commandTimeoutMillis(redis) + (required > 0 ? waitTimeout.toMillis() : 0);
        List<Object> out = new ArrayList<>(keys.size() + 1);
        redis.executePipelined((RedisCallback<Object>) c -> {
            if (!(unwrap(c) instanceof LettuceConnection lettuce)) {
                throw new IllegalStateException("xaddAll requires a Lettuce connection");
            }
            // 管道模式下 getNativeConnection 返回专用连接的异步命令接口；不进 Spring 的管道结果，closePipeline 返回空列表
            RedisClusterAsyncCommands<byte[], byte[]> async = lettuce.getNativeConnection();
            XAddArgs args = new XAddArgs().maxlen(maxLen).approximateTrimming();
            List<RedisFuture<?>> futures = new ArrayList<>(keys.size() + 1);
            for (int i = 0; i < keys.size(); i++) {
                futures.add(async.xadd(bytes(keys.get(i)), args, bodies.get(i)));
            }
            if (required > 0) {
                futures.add(async.waitForReplication(required, Math.max(1, waitTimeout.toMillis())));
            }
            async.flushCommands();
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(awaitMillis);
            for (RedisFuture<?> f : futures) {
                out.add(await(f, deadline));
            }
            return null;
        });
        return out;
    }

    /** 等一个 future 到截止时刻：成功返回其值，失败返回异常对象（不抛）。 */
    private static Object await(RedisFuture<?> future, long deadlineNanos) {
        try {
            Object value = future.get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
            return value == null ? new IllegalStateException("Redis returned no reply") : value;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            return cause instanceof Exception ex ? ex : new IllegalStateException(cause);
        } catch (TimeoutException e) {
            return new QueryTimeoutException("Redis command timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new IllegalStateException("Interrupted while waiting for Redis", e);
        }
    }

    /** 客户端命令超时（毫秒）：取 Lettuce 连接工厂的配置，拿不到时按 Lettuce 默认 60 秒。 */
    private static long commandTimeoutMillis(StringRedisTemplate redis) {
        return redis.getConnectionFactory() instanceof LettuceConnectionFactory f ? f.getTimeout() : 60_000;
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
