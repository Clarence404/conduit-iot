package dev.conduit.common.bus;

import dev.conduit.common.message.RawMessage;
import dev.conduit.common.message.RawMessageCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.Limit;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisPipelineException;
import org.springframework.data.redis.connection.lettuce.LettuceExceptionConverter;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * {@link MessageBus} 的 Redis Streams 实现：上行流用 XADD/XREADGROUP/XACK，
 * 崩溃遗留消息用 XPENDING+XCLAIM 重新认领，失败消息写入独立的死信流。
 * 处于 transport（写入）与 server 流水线（消费）之间。
 *
 * <p>按设备分流（V0.5-A）：每次发布调用开始时从 {@link BusLayoutHolder} 取一次布局，按 deviceKey 落到当前 epoch 的流
 * （无 deviceKey 的条目写流 0），每条流按 {@code ceil(maxLen / S)} 近似裁剪，总保留量不变；尚无布局时写旧单流
 * （{@code conduit.bus.stream-key}，按 maxLen 裁剪）并每分钟最多记一条 WARN；持有者要求先读布局（transport）而从未读成功时，
 * 发布直接失败（单条抛出、批量逐条失败），不写任何流。读与认领覆盖当前与上一 epoch 的全部流，
 * 每条流的消费组在首次使用前建立并记住，不每次轮询都重发。
 */
public class RedisStreamMessageBus implements MessageBus {

    private static final Logger log = LoggerFactory.getLogger(RedisStreamMessageBus.class);

    /** 批大小配成「不限」时，单次认领仍取有界数量：XPENDING 的 COUNT 必须为正数。 */
    private static final int DEFAULT_CLAIM_COUNT = 1000;
    private static final long NO_LAYOUT_WARN_INTERVAL_MILLIS = 60_000;

    // Lettuce's generic execute() cannot decode integer replies, so XPENDING goes through a script.
    private static final LettuceExceptionConverter EXCEPTION_CONVERTER = new LettuceExceptionConverter();

    private static final DefaultRedisScript<List> PENDING_IDLE = new DefaultRedisScript<>(
            "return redis.call('XPENDING', KEYS[1], ARGV[1], 'IDLE', ARGV[2], '-', '+', ARGV[3])", List.class);

    private final StringRedisTemplate redis;
    private final MessageBusProperties props;
    private final BusLayoutHolder holder;
    private final LongSupplier clockMillis;
    /** 上次「尚无布局」WARN 的时刻；MIN_VALUE 表示还没记过。 */
    private final AtomicLong lastNoLayoutWarn = new AtomicLong(Long.MIN_VALUE);
    /** 已确认建立过消费组的「组 + 流键」，避免每次读都重发 XGROUP CREATE。 */
    private final Set<String> knownGroups = ConcurrentHashMap.newKeySet();
    /** 认领轮转的起点：每次调用加一，从下一条流开始。 */
    private final AtomicInteger claimCursor = new AtomicInteger();

    /** 不持有任何布局（始终写读旧单流）的实例，供不涉及分流的调用方与测试使用。 */
    public RedisStreamMessageBus(StringRedisTemplate redis, MessageBusProperties props) {
        this(redis, props, new BusLayoutHolder(new RedisBusLayoutStore(redis)));
    }

    /**
     * @param holder 布局持有者；批量与单条发布都经它取布局，由 transport / server 负责刷新
     */
    public RedisStreamMessageBus(StringRedisTemplate redis, MessageBusProperties props, BusLayoutHolder holder) {
        this(redis, props, holder, System::currentTimeMillis);
    }

    /** 测试用：可注入时钟，验证「尚无布局」WARN 的限频。 */
    RedisStreamMessageBus(StringRedisTemplate redis, MessageBusProperties props, BusLayoutHolder holder,
                          LongSupplier clockMillis) {
        this.redis = redis;
        this.props = props;
        this.holder = holder;
        this.clockMillis = clockMillis;
    }

    /** XADD 到该设备所在的流（按调用开始时的布局），按该流的 maxLen 近似裁剪（超长时最旧消息会被丢弃）。 */
    @Override
    public String publish(RawMessage message) {
        try (BusLayoutHolder.Lease lease = holder.begin()) {
            if (!lease.ready()) {
                throw notReady();
            }
            BusLayout layout = layoutOrWarn(lease);
            return xadd(keyFor(layout, message), RawMessageCodec.toFields(message), maxLenFor(layout),
                    props.replicaAcks());
        }
    }

    /**
     * 管道提交整批 XADD：一次网络往返，吞吐不再受「每条消息一次往返」的限制。各条按设备写到调用开始时布局的对应流，
     * 命令按入参顺序发出，因此结果直接按下标映射；返回值与入参等长同序。
     * 管道中某条失败（如某条流键类型错误）不影响其他条（含不同流），逐条映射结果、不向外抛（在途命令遇连接故障也记在各自条目上）；取不到连接时照常抛出。
     * replicaAcks &gt; 0 时在管道末尾追加 WAIT（覆盖本批写到的全部流），从库确认数不足则整批成功条目改为失败（上游不 PUBACK、重投），
     * WAIT 应答本身出错也按整批失败处理；replicaAcks 为 0 时不发 WAIT。
     */
    @Override
    public List<PublishResult> publish(List<RawMessage> messages) {
        if (messages.isEmpty()) {
            return List.of();
        }
        try (BusLayoutHolder.Lease lease = holder.begin()) {
            if (!lease.ready()) {
                IllegalStateException failure = notReady();
                List<PublishResult> failed = new ArrayList<>(messages.size());
                for (int i = 0; i < messages.size(); i++) {
                    failed.add(PublishResult.failed(failure));
                }
                return failed;
            }
            BusLayout layout = layoutOrWarn(lease);
            return publishBatch(messages, layout);
        }
    }

    private List<PublishResult> publishBatch(List<RawMessage> messages, BusLayout layout) {
        final int required = props.replicaAcks();
        final long maxLen = maxLenFor(layout);
        final List<String> keys = new ArrayList<>(messages.size());
        for (RawMessage message : messages) {
            keys.add(keyFor(layout, message));
        }
        List<Map<byte[], byte[]>> bodies = new ArrayList<>(messages.size());
        for (RawMessage message : messages) {
            Map<byte[], byte[]> fields = new LinkedHashMap<>();
            RawMessageCodec.toFields(message).forEach((k, v) -> fields.put(bytes(k), bytes(v)));
            bodies.add(fields);
        }
        // 逐条结果：成功为 id，失败为异常（见 ReplicaAck.xaddAll 为何不用 Spring 的管道结果）
        List<Object> raw = ReplicaAck.xaddAll(redis, keys, bodies, maxLen, required, props.replicaAckTimeout());
        // WAIT 的应答在列表最后一项；缺失或不是整数（含异常）也视为确认不足
        IllegalStateException replicaFailure = null;
        if (required > 0) {
            Object waitReply = raw != null && raw.size() > messages.size() ? raw.get(messages.size()) : null;
            long acked = ReplicaAck.toCount(waitReply);
            if (acked < required) {
                replicaFailure = ReplicaAck.insufficient(acked, required);
            }
        }
        List<PublishResult> results = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Object value = raw != null && i < raw.size() ? raw.get(i) : null;
            String id = entryId(value);
            if (id != null) {
                results.add(replicaFailure == null ? PublishResult.ok(id)
                        : PublishResult.failed(new IllegalStateException(replicaFailure.getMessage())));
            } else if (value instanceof Exception e) {
                results.add(PublishResult.failed(new IllegalStateException("XADD failed", e)));
            } else {
                results.add(PublishResult.failed(
                        new IllegalStateException("XADD returned no id for " + keys.get(i))));
            }
        }
        return results;
    }

    /**
     * 管道结果中的条目 id：通常为 {@link RecordId}；防御性地也接受字符串或字节数组形式的原始应答。其他类型返回 null。
     */
    private static String entryId(Object value) {
        if (value instanceof RecordId id) {
            return id.getValue();
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof byte[] b) {
            return new String(b, StandardCharsets.UTF_8);
        }
        return null;
    }

    /**
     * 持有者从未读成功布局时的发布失败：不能按「尚无布局」写旧单流（升级完成后没人读它，确认后的消息会丢），
     * 让上游不 PUBACK、稍后重试。按限频记 WARN（与「尚无布局」共用限频）。
     */
    private IllegalStateException notReady() {
        long now = clockMillis.getAsLong();
        long last = lastNoLayoutWarn.get();
        if ((last == Long.MIN_VALUE || now - last >= NO_LAYOUT_WARN_INTERVAL_MILLIS)
                && lastNoLayoutWarn.compareAndSet(last, now)) {
            log.warn("Bus layout has not been read yet, refusing to publish (messages are retried, not acknowledged)");
        }
        return new IllegalStateException("Bus layout has not been read yet");
    }

    /** 取本次调用的布局；确认尚无布局时按限频记 WARN 并返回 null（写旧单流）。 */
    private BusLayout layoutOrWarn(BusLayoutHolder.Lease lease) {
        BusLayout layout = lease.layout().orElse(null);
        if (layout == null) {
            long now = clockMillis.getAsLong();
            long last = lastNoLayoutWarn.get();
            if ((last == Long.MIN_VALUE || now - last >= NO_LAYOUT_WARN_INTERVAL_MILLIS)
                    && lastNoLayoutWarn.compareAndSet(last, now)) {
                log.warn("No bus layout yet, publishing to legacy stream {}", props.streamKey());
            }
        }
        return layout;
    }

    /** 消息要写的流键：无布局为旧单流；无 deviceKey 的条目固定写流 0；否则按设备 → 槽 → 流。 */
    private String keyFor(BusLayout layout, RawMessage message) {
        if (layout == null) {
            return props.streamKey();
        }
        String deviceKey = message.deviceKey();
        return deviceKey == null ? layout.streamKey(0) : layout.keyFor(deviceKey);
    }

    /** 每条流的近似上限：分流后为 ceil(maxLen / S)，总保留量与单流时相同；旧单流为 maxLen。 */
    private long maxLenFor(BusLayout layout) {
        return layout == null ? props.maxLen() : Math.ceilDiv(props.maxLen(), (long) layout.streams());
    }

    /** 当前布局的全部流 + 上一布局的全部流；尚无布局时只有旧单流。 */
    @Override
    public List<String> readableKeys() {
        return keysOf(holder.current().orElse(null));
    }

    /** 给定布局下的可读流：当前流在前、上一 epoch 的流在后；布局为 null 时只有旧单流。 */
    private List<String> keysOf(BusLayout layout) {
        if (layout == null) {
            return List.of(props.streamKey());
        }
        List<String> keys = new ArrayList<>(layout.currentKeys());
        keys.addAll(layout.prevKeys());
        return keys;
    }

    /** 对全部可读流执行 XGROUP CREATE 并记住（显式调用总是重发，用于流被删除后的 NOGROUP 恢复）。 */
    @Override
    public void ensureGroup(String group) {
        for (String key : readableKeys()) {
            createGroup(key, group);
        }
    }

    /** 只对尚未记住的流建组：布局切换后新出现的流在首次读 / 认领前补建。 */
    private void ensureKnownGroups(String group, List<String> keys) {
        for (String key : keys) {
            if (!knownGroups.contains(group + '\u0000' + key)) {
                createGroup(key, group);
            }
        }
    }

    /** XGROUP CREATE（从 0-0 起、MKSTREAM），忽略 BUSYGROUP（组已存在），其他错误原样抛出；成功后记住。 */
    private void createGroup(String streamKey, String group) {
        byte[] key = bytes(streamKey);
        try {
            redis.execute((RedisCallback<String>) c ->
                    c.streamCommands().xGroupCreate(key, group, ReadOffset.from("0-0"), true));
        } catch (RedisSystemException e) {
            String msg = String.valueOf(e.getMostSpecificCause().getMessage());
            if (!msg.contains("BUSYGROUP")) {
                throw e;
            }
        }
        knownGroups.add(group + '\u0000' + streamKey);
    }

    /** count 为非正数（约定用 -1）时不设 COUNT，一次取走当前可读的全部消息，即批大小「不限」。 */
    private static StreamReadOptions readOptions(int count, Duration block) {
        StreamReadOptions options = StreamReadOptions.empty().block(block);
        return count > 0 ? options.count(count) : options;
    }

    /**
     * 一次 XREADGROUP 读取全部可读流中组内尚未投递的新消息（lastConsumed），deliveryCount 固定为 1。
     * count 按<b>当前布局</b>的流数均分（向上取整），上一 epoch 的流用同样的每流 COUNT：旧流只剩排空的余量，
     * 不能因为它们把当前流的批变小（spec 4：批大小不变）。因此合计最多约 count + 每流 COUNT × 旧流数条，
     * 只在切换期间出现。count 非正数表示不限。
     */
    @Override
    public List<Delivery> read(String group, String consumer, int count, Duration block) {
        // 同一次读只用一个布局快照，键与每流 COUNT 一致
        BusLayout layout = holder.current().orElse(null);
        List<String> keys = keysOf(layout);
        ensureKnownGroups(group, keys);
        @SuppressWarnings("unchecked")
        StreamOffset<String>[] offsets = keys.stream()
                .map(k -> StreamOffset.create(k, ReadOffset.lastConsumed()))
                .toArray(StreamOffset[]::new);
        // XREADGROUP 的 COUNT 按每条流计：按当前流数均分（向上取整），当前流合计约不超过 count，批大小与单流时同量级
        int currentStreams = layout == null ? 1 : layout.streams();
        int perStream = count > 0 ? (int) Math.ceilDiv(count, (long) currentStreams) : count;
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                Consumer.from(group, consumer), readOptions(perStream, block), offsets);
        if (records == null) {
            return List.of();
        }
        return records.stream()
                .map(r -> new Delivery(r.getStream(), r.getId().getValue(), toStringMap(r.getValue()), 1))
                .toList();
    }

    /**
     * 按流轮转认领：本次从上次起点的下一条流开始，逐流取空闲超时的条目，各流合计不超过 count（非正数时取有界默认值）。
     * 轮转保证某条流积压很多时，其他流的遗留条目也能被认领到。
     */
    @Override
    public List<Delivery> claimStale(String group, String consumer, Duration minIdle, int count) {
        List<String> keys = readableKeys();
        ensureKnownGroups(group, keys);
        // XPENDING 必须给正数 COUNT，没有「不限」的写法；批大小配成不限时在这里退回有界值，
        // 调用方本来就是 while(claimOnce() > 0) 反复取，分多次认领完全等价。
        int limit = count > 0 ? count : DEFAULT_CLAIM_COUNT;
        int start = Math.floorMod(claimCursor.getAndIncrement(), keys.size());
        List<Delivery> result = new ArrayList<>();
        for (int j = 0; j < keys.size() && result.size() < limit; j++) {
            String key = keys.get((start + j) % keys.size());
            result.addAll(claimFrom(key, group, consumer, minIdle, limit - result.size()));
        }
        return result;
    }

    /**
     * 单条流：先用 XPENDING IDLE 在服务端筛出空闲超时的条目并取得既有投递次数，再 XCLAIM 转给当前消费者；
     * deliveryCount = 既有次数 + 1。
     */
    private List<Delivery> claimFrom(String key, String group, String consumer, Duration minIdle, int count) {
        // IDLE filter runs server-side so the count window only holds genuinely stale entries
        // (Spring Data Redis 3.5 XPendingOptions has no IDLE support, hence the raw command).
        List<Object[]> stale = pendingIdle(key, group, minIdle, count);
        if (stale.isEmpty()) {
            return List.of();
        }
        Map<String, Long> previousCounts = new LinkedHashMap<>();
        stale.forEach(e -> previousCounts.put((String) e[0], (Long) e[1]));

        List<MapRecord<String, Object, Object>> claimed = redis.opsForStream().claim(
                key, group, consumer, minIdle,
                previousCounts.keySet().stream().map(RecordId::of).toArray(RecordId[]::new));

        return claimed.stream()
                .map(r -> {
                    String id = r.getId().getValue();
                    return new Delivery(key, id, toStringMap(r.getValue()), previousCounts.getOrDefault(id, 0L) + 1);
                })
                .toList();
    }

    /** XPENDING key group IDLE ms - + count; returns {id, totalDeliveryCount} per entry. */
    private List<Object[]> pendingIdle(String key, String group, Duration minIdle, int count) {
        List<?> rows = (List<?>) redis.execute(PENDING_IDLE, List.of(key),
                group, Long.toString(minIdle.toMillis()), Integer.toString(count));
        List<Object[]> result = new java.util.ArrayList<>();
        if (rows != null) {
            for (Object row : rows) {
                List<?> f = (List<?>) row; // [id, consumer, idleMs, deliveryCount]
                result.add(new Object[]{String.valueOf(f.get(0)), (Long) f.get(3)});
            }
        }
        return result;
    }

    /**
     * 按投递所在的流分组 XACK；列表为空直接返回。只涉及一条流时直接发，多条流时放进一个管道，一次往返。
     * 管道中任一命令失败时抛出转换后的数据访问异常（如连接故障为 RedisConnectionFailureException），由调用方按可恢复与否重试。
     */
    @Override
    public void ack(String group, List<Delivery> deliveries) {
        if (deliveries.isEmpty()) {
            return;
        }
        Map<String, List<String>> byStream = new LinkedHashMap<>();
        for (Delivery d : deliveries) {
            byStream.computeIfAbsent(d.stream(), k -> new ArrayList<>()).add(d.id());
        }
        if (byStream.size() == 1) {
            Map.Entry<String, List<String>> only = byStream.entrySet().iterator().next();
            redis.opsForStream().acknowledge(only.getKey(), group, only.getValue().toArray(String[]::new));
            return;
        }
        try {
            redis.executePipelined((RedisCallback<Object>) c -> {
                byStream.forEach((key, ids) -> c.streamCommands().xAck(bytes(key), group,
                        ids.stream().map(RecordId::of).toArray(RecordId[]::new)));
                return null;
            });
        } catch (RedisPipelineException e) {
            // 管道异常的 cause 是 Lettuce 原生异常；转成 Spring 的数据访问异常，调用方才能识别连接故障等可恢复错误
            if (e.getCause() instanceof Exception cause) {
                DataAccessException translated = EXCEPTION_CONVERTER.convert(cause);
                if (translated != null) {
                    throw translated;
                }
            }
            throw e;
        }
    }

    /** 先 recordDead 再 ack；顺序不可颠倒，避免写死信前崩溃导致消息丢失。 */
    @Override
    public void deadLetter(String group, Delivery delivery, String reason) {
        recordDead(delivery, reason, Map.of());
        ack(group, List.of(delivery));
    }

    /** 在原始字段上叠加 details 与标准字段（reason、所在流等，不可被 details 覆盖）后写入死信流。 */
    @Override
    public void recordDead(Delivery delivery, String reason, Map<String, String> details) {
        Map<String, String> fields = new LinkedHashMap<>(delivery.fields());
        fields.putAll(details);
        // 标准字段最后写入，details 不能覆盖
        fields.put("reason", reason);
        fields.put("stream", delivery.stream());
        fields.put("originalId", delivery.id());
        fields.put("deliveryCount", Long.toString(delivery.deliveryCount()));
        fields.put("failedAt", Long.toString(System.currentTimeMillis()));
        xadd(props.deadKey(), fields, props.deadMaxLen());
    }

    /** 原始消息直接写死信（不经上行流）；字段见 {@link #rawDeadFields}。 */
    @Override
    public void recordRawDead(RawMessage raw, String reason, Map<String, String> details) {
        xadd(props.deadKey(), rawDeadFields(raw, reason, details, System.currentTimeMillis()), props.deadMaxLen());
    }

    /**
     * 组装原始消息的死信字段：payload 截断到 {@link MessageBus#RAW_DEAD_PAYLOAD_LIMIT} 字节后按常规编码，
     * 再叠加 details，最后写入标准字段（reason、failedAt、payloadBytes、payloadTruncated），details 不能覆盖它们。
     * 截断按字节进行，可能切在多字节字符中间；死信只供排障，不再解码重放。
     */
    static Map<String, String> rawDeadFields(RawMessage raw, String reason, Map<String, String> details, long now) {
        byte[] payload = raw.payload();
        boolean truncated = payload.length > RAW_DEAD_PAYLOAD_LIMIT;
        RawMessage stored = truncated
                ? new RawMessage(raw.productKey(), raw.deviceKey(), raw.type(),
                        java.util.Arrays.copyOf(payload, RAW_DEAD_PAYLOAD_LIMIT), raw.receivedAt(), raw.attributes())
                : raw;
        Map<String, String> fields = new LinkedHashMap<>(RawMessageCodec.toFields(stored));
        fields.putAll(details);
        fields.put("reason", reason);
        fields.put("failedAt", Long.toString(now));
        fields.put("payloadBytes", Integer.toString(payload.length));
        fields.put("payloadTruncated", Boolean.toString(truncated));
        return fields;
    }

    /** XRANGE 指定流 [startId, endId]，最多 count 条（count 必须大于 0，否则抛 IllegalArgumentException）；不经过消费组，deliveryCount 固定为 0。 */
    @Override
    public List<Delivery> range(String streamKey, String startId, String endId, int count) {
        if (count <= 0) {
            throw new IllegalArgumentException("count 必须大于 0，实际为 " + count);
        }
        List<MapRecord<String, Object, Object>> records = redis.opsForStream()
                .range(streamKey, Range.closed(startId, endId), Limit.limit().count(count));
        if (records == null) {
            return List.of();
        }
        return records.stream()
                .map(r -> new Delivery(streamKey, r.getId().getValue(), toStringMap(r.getValue()), 0))
                .toList();
    }

    /** 死信写入：不要求复制确认（死信本身是失败路径，行为保持不变）。 */
    private String xadd(String key, Map<String, String> fields, long maxLen) {
        return xadd(key, fields, maxLen, 0);
    }

    /**
     * 以字节方式 XADD 并近似裁剪到 maxLen；Redis 未返回 id 时抛 IllegalStateException。
     * required &gt; 0 时在同一连接上紧跟 WAIT，确认数不足抛 IllegalStateException（消息已写入主库，上游按失败重投）。
     */
    private String xadd(String key, Map<String, String> fields, long maxLen, int required) {
        Map<byte[], byte[]> raw = new LinkedHashMap<>();
        fields.forEach((k, v) -> raw.put(bytes(k), bytes(v)));
        if (required > 0) {
            return ReplicaAck.xaddAndWait(redis, key, raw, maxLen, required, props.replicaAckTimeout());
        }
        RecordId id = redis.execute((RedisCallback<RecordId>) c -> c.streamCommands().xAdd(
                StreamRecords.rawBytes(raw).withStreamKey(bytes(key)),
                XAddOptions.maxlen(maxLen).approximateTrimming(true)));
        if (id == null) {
            throw new IllegalStateException("XADD returned no id for " + key);
        }
        return id.getValue();
    }

    private static Map<String, String> toStringMap(Map<Object, Object> value) {
        Map<String, String> result = new LinkedHashMap<>();
        value.forEach((k, v) -> result.put(String.valueOf(k), String.valueOf(v)));
        return result;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
