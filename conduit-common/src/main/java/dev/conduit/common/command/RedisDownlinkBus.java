package dev.conduit.common.command;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link DownlinkBus} 的 Redis Streams 实现，用法与上行的 RedisStreamMessageBus 一致：
 * XADD（近似裁剪）、XREADGROUP、XPENDING+XCLAIM 认领、XACK。
 */
public class RedisDownlinkBus implements DownlinkBus {

    // Lettuce 的 execute() 解不了整数应答，XPENDING 经脚本调用（同上行总线）。
    private static final DefaultRedisScript<List> PENDING_IDLE = new DefaultRedisScript<>(
            "return redis.call('XPENDING', KEYS[1], ARGV[1], 'IDLE', ARGV[2], '-', '+', ARGV[3])", List.class);

    private final StringRedisTemplate redis;
    private final DownlinkBusProperties props;

    public RedisDownlinkBus(StringRedisTemplate redis, DownlinkBusProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /** XADD 到下行流并按 maxLen 近似裁剪；Redis 未返回 id 时抛 IllegalStateException。 */
    @Override
    public String publish(DownlinkCommand command) {
        Map<byte[], byte[]> raw = new LinkedHashMap<>();
        DownlinkCodec.toFields(command).forEach((k, v) -> raw.put(bytes(k), bytes(v)));
        RecordId id = redis.execute((RedisCallback<RecordId>) c -> c.streamCommands().xAdd(
                StreamRecords.rawBytes(raw).withStreamKey(bytes(props.streamKey())),
                XAddOptions.maxlen(props.maxLen()).approximateTrimming(true)));
        if (id == null) {
            throw new IllegalStateException("XADD returned no id for " + props.streamKey());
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

    /** XREADGROUP 读取尚未投递的新指令，deliveryCount 固定为 1。 */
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
        return records.stream().map(r -> toDelivery(r, 1)).toList();
    }

    /** 先 XPENDING IDLE 取得空闲条目与既有投递次数，再 XCLAIM 转给当前消费者；deliveryCount = 既有次数 + 1。 */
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
        return claimed.stream()
                .map(r -> toDelivery(r, previous.getOrDefault(r.getId().getValue(), 0L) + 1))
                .toList();
    }

    /** XACK；ids 为空直接返回。 */
    @Override
    public void ack(String group, List<String> ids) {
        if (ids.isEmpty()) {
            return;
        }
        redis.opsForStream().acknowledge(props.streamKey(), group, ids.toArray(String[]::new));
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
