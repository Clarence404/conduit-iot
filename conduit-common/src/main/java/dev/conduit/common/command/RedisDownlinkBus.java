package dev.conduit.common.command;

import dev.conduit.common.bus.ReplicaAck;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * {@link DownlinkBus} 的 Redis Streams 实现，用法与上行的 RedisStreamMessageBus 一致：
 * XADD（近似裁剪）、XREADGROUP、XPENDING+XCLAIM 认领、XACK。
 *
 * <p>无法解码的条目（缺字段、expiresAt 不是数字）在 read / claimStale 中逐条挑出：记 ERROR（带条目 id）后直接 ack 跳过，
 * 只返回其余条目。否则一个坏条目会让整次调用抛异常，且它留在待确认列表里每次都被认领、永远堵住消费者。
 */
public class RedisDownlinkBus implements DownlinkBus {

    // Lettuce 的 execute() 解不了整数应答，XPENDING 经脚本调用（同上行总线）。
    private static final Logger log = LoggerFactory.getLogger(RedisDownlinkBus.class);

    private static final DefaultRedisScript<List> PENDING_IDLE = new DefaultRedisScript<>(
            "return redis.call('XPENDING', KEYS[1], ARGV[1], 'IDLE', ARGV[2], '-', '+', ARGV[3])", List.class);

    private final StringRedisTemplate redis;
    private final DownlinkBusProperties props;
    private final int replicaAcks;
    private final Duration replicaAckTimeout;

    /** 不要求复制确认（replicaAcks = 0），行为同旧版。 */
    public RedisDownlinkBus(StringRedisTemplate redis, DownlinkBusProperties props) {
        this(redis, props, 0, Duration.ofSeconds(1));
    }

    /**
     * @param replicaAcks       写入后要求的从库确认数（WAIT），0 表示不等待；取自 {@code conduit.bus.replica-acks}
     * @param replicaAckTimeout WAIT 最长等待时间
     */
    public RedisDownlinkBus(StringRedisTemplate redis, DownlinkBusProperties props,
                            int replicaAcks, Duration replicaAckTimeout) {
        this.redis = redis;
        this.props = props;
        this.replicaAcks = replicaAcks;
        this.replicaAckTimeout = replicaAckTimeout;
    }

    /**
     * XADD 到下行流并按 maxLen 近似裁剪；Redis 未返回 id 时抛 IllegalStateException。
     * replicaAcks &gt; 0 时同一连接上紧跟 WAIT，确认不足抛 IllegalStateException（调用方按「写流结果未知」处理）。
     */
    @Override
    public String publish(DownlinkCommand command) {
        Map<byte[], byte[]> raw = new LinkedHashMap<>();
        DownlinkCodec.toFields(command).forEach((k, v) -> raw.put(bytes(k), bytes(v)));
        Object[] out = new Object[2];
        redis.execute((RedisCallback<Void>) c -> {
            out[0] = c.streamCommands().xAdd(
                    StreamRecords.rawBytes(raw).withStreamKey(bytes(props.streamKey())),
                    XAddOptions.maxlen(props.maxLen()).approximateTrimming(true));
            if (replicaAcks > 0 && out[0] != null) {
                out[1] = ReplicaAck.sendWait(c, replicaAcks, replicaAckTimeout);
            }
            return null;
        });
        if (!(out[0] instanceof RecordId id)) {
            throw new IllegalStateException("XADD returned no id for " + props.streamKey());
        }
        if (replicaAcks > 0) {
            long acked = ReplicaAck.toCount(out[1]);
            if (acked < replicaAcks) {
                throw ReplicaAck.insufficient(acked, replicaAcks);
            }
        }
        return id.getValue();
    }

    /** XGROUP CREATE（从 0-0 起、MKSTREAM），忽略 BUSYGROUP，其他错误原样抛出。 */
    @Override
    public void ensureGroup(String group) {
        byte[] key = bytes(props.streamKey());
        try {
            redis.execute((RedisCallback<String>) c ->
                    c.streamCommands().xGroupCreate(key, group, ReadOffset.from("0-0"), true));
        } catch (RedisSystemException e) {
            if (!String.valueOf(e.getMostSpecificCause().getMessage()).contains("BUSYGROUP")) {
                throw e;
            }
        }
    }

    /** XREADGROUP 读取尚未投递的新指令，deliveryCount 固定为 1；坏条目 ack 后跳过（见类注释）。 */
    @Override
    public List<DownlinkDelivery> read(String group, String consumer, int count, Duration block) {
        StreamReadOptions options = StreamReadOptions.empty().block(block);
        if (count > 0) {
            options = options.count(count);
        }
        @SuppressWarnings("unchecked")
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                Consumer.from(group, consumer), options,
                StreamOffset.create(props.streamKey(), ReadOffset.lastConsumed()));
        if (records == null) {
            return List.of();
        }
        return decodeAndSkipMalformed(group, records, id -> 1L);
    }

    /**
     * 先 XPENDING IDLE 取得空闲条目与既有投递次数，再 XCLAIM 转给当前消费者；deliveryCount = 既有次数 + 1。
     * 坏条目 ack 后跳过（见类注释）。
     */
    @Override
    public List<DownlinkDelivery> claimStale(String group, String consumer, Duration minIdle, int count) {
        List<?> rows = (List<?>) redis.execute(PENDING_IDLE, List.of(props.streamKey()),
                group, Long.toString(minIdle.toMillis()), Integer.toString(count > 0 ? count : 1000));
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        Map<String, Long> previous = new LinkedHashMap<>();
        for (Object row : rows) {
            List<?> f = (List<?>) row; // [id, consumer, idleMs, deliveryCount]
            previous.put(String.valueOf(f.get(0)), (Long) f.get(3));
        }
        List<MapRecord<String, Object, Object>> claimed = redis.opsForStream().claim(
                props.streamKey(), group, consumer, minIdle,
                previous.keySet().stream().map(RecordId::of).toArray(RecordId[]::new));
        return decodeAndSkipMalformed(group, claimed, id -> previous.getOrDefault(id, 0L) + 1);
    }

    /** XACK；ids 为空直接返回。 */
    @Override
    public void ack(String group, List<String> ids) {
        if (ids.isEmpty()) {
            return;
        }
        redis.opsForStream().acknowledge(props.streamKey(), group, ids.toArray(String[]::new));
    }

    /** 解码一批记录，坏条目 ack 掉；ack 失败只记 WARN（条目留在待确认列表，下次认领时再跳过），仍返回好的条目。 */
    private List<DownlinkDelivery> decodeAndSkipMalformed(String group, List<MapRecord<String, Object, Object>> records,
                                                          ToLongFunction<String> deliveryCount) {
        List<String> malformed = new ArrayList<>();
        List<DownlinkDelivery> deliveries = decodeAll(records, deliveryCount, malformed);
        if (!malformed.isEmpty()) {
            try {
                ack(group, malformed);
            } catch (RuntimeException e) {
                log.warn("Could not ack malformed downlink entries {}: {}", malformed, e.getMessage());
            }
        }
        return deliveries;
    }

    /**
     * 逐条解码；解码失败的条目记一行 ERROR（条目 id 与原因，不记字段内容）并把 id 收进 malformed，不影响其他条目。
     *
     * @param deliveryCount 按条目 id 给出投递次数
     * @param malformed     输出：无法解码的条目 id，按原顺序
     */
    static List<DownlinkDelivery> decodeAll(List<MapRecord<String, Object, Object>> records,
                                            ToLongFunction<String> deliveryCount, List<String> malformed) {
        List<DownlinkDelivery> out = new ArrayList<>(records.size());
        for (MapRecord<String, Object, Object> r : records) {
            String id = r.getId().getValue();
            try {
                out.add(toDelivery(r, deliveryCount.applyAsLong(id)));
            } catch (IllegalArgumentException e) {
                log.error("Skipping malformed downlink entry {}: {}", id, e.getMessage());
                malformed.add(id);
            }
        }
        return out;
    }

    private static DownlinkDelivery toDelivery(MapRecord<String, Object, Object> r, long deliveryCount) {
        Map<String, String> fields = new LinkedHashMap<>();
        r.getValue().forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
        return new DownlinkDelivery(r.getId().getValue(), DownlinkCodec.fromFields(fields), deliveryCount);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
