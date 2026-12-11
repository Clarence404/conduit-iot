package dev.conduit.server.rules.runtime;

import dev.conduit.common.redis.LuaScripts;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 规则运行时读上行流的薄封装：不带消费组的 {@code XREAD}，以及一次往返取「首条目、流尾、最大已删除 id、Redis 时间」
 * （{@code XINFO STREAM} 与 {@code XRANGE - + COUNT 1}，见 {@code redis/rules-stream-info.lua}）。
 *
 * <p>{@code XREAD} 不带 BLOCK、走共享连接：每条持有的流一个读者，带 BLOCK 时每个读者都要从 Lettuce 连接池借一条专用连接
 * （池上限 16，与入库流水线的阻塞读共用），流数一多就会把入库挤得借不到连接。读到空时由调用方短暂休眠再读。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class StreamReader {

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> INFO = LuaScripts.load("redis/rules-stream-info.lua", List.class);

    /**
     * 流的位置信息。
     *
     * @param exists        流键是否存在
     * @param firstId       首条目 id；流为空或不存在为 null
     * @param lastGenerated 最后写入过的条目 id（不存在为 {@code 0-0}）
     * @param maxDeleted    XDEL 删除过的最大条目 id（没有为 {@code 0-0}；Redis 的 MAXLEN 裁剪不更新它）
     * @param redisNowMs    Redis 服务端当前毫秒
     * @param entriesAdded  历史上写入过的总条数
     * @param length        当前条数
     */
    public record Info(boolean exists, String firstId, String lastGenerated, String maxDeleted, long redisNowMs,
                       long entriesAdded, long length) {

        /**
         * 读取位置 position 之后是否有条目在被读之前就被裁掉（spec 6.5「截断」）：
         * <ul>
         *   <li>从未读过（{@code 0-0}）：流里有过的条目少了（写入总数大于当前条数）；</li>
         *   <li>否则：存档位置早于当前最早的条目；流已被裁空而流尾在位置之后；或 XDEL 删过位置之后的条目。</li>
         * </ul>
         * 存档位置那一条本身恰好被裁掉、而它之后的条目都还在时也会判为截断（无法区分），与 spec 的判据一致。
         */
        boolean truncatedAfter(String position) {
            if (!exists) {
                return false;
            }
            if (StreamIds.compare(maxDeleted, position) > 0) {
                return true;
            }
            if (StreamIds.compare(position, StreamIds.ZERO) <= 0) {
                return entriesAdded > length;
            }
            if (firstId == null) {
                return StreamIds.compare(lastGenerated, position) > 0;
            }
            return StreamIds.compare(firstId, position) > 0;
        }

        /** 积压（毫秒）：流尾的毫秒 − 已处理位置的毫秒；已读到流尾为 0。 */
        long lagMs(String position) {
            if (StreamIds.compare(position, lastGenerated) >= 0) {
                return 0;
            }
            return Math.max(0, StreamIds.millis(lastGenerated) - StreamIds.millis(position));
        }

        /** 保留窗口（毫秒）：当前时间 − 首条目的毫秒；流为空为 0。 */
        long windowMs() {
            return firstId == null ? 0 : Math.max(0, redisNowMs - StreamIds.millis(firstId));
        }
    }

    private final StringRedisTemplate redis;

    public StreamReader(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 读 afterId 之后的最多 count 条（不阻塞；流不存在或没有新条目时返回空列表），按 id 升序。
     */
    public List<MapRecord<String, String, String>> read(String key, String afterId, int count) {
        List<MapRecord<String, Object, Object>> raw = redis.opsForStream().read(
                StreamReadOptions.empty().count(count), StreamOffset.create(key, ReadOffset.from(afterId)));
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<MapRecord<String, String, String>> out = new ArrayList<>(raw.size());
        for (MapRecord<String, Object, Object> r : raw) {
            Map<String, String> fields = new LinkedHashMap<>();
            r.getValue().forEach((k, v) -> fields.put(String.valueOf(k), String.valueOf(v)));
            out.add(StreamRecords.newRecord().in(key).withId(r.getId()).ofMap(fields));
        }
        return out;
    }

    /** 一次往返读取流的位置信息。 */
    public Info info(String key) {
        List<?> r = redis.execute(INFO, List.of(key));
        if (r == null || r.size() < 7) {
            throw new IllegalStateException("rules-stream-info.lua returned " + r + " for " + key);
        }
        String first = String.valueOf(r.get(1));
        return new Info(num(r.get(0)) == 1, first.isEmpty() ? null : first, String.valueOf(r.get(2)),
                String.valueOf(r.get(3)), num(r.get(4)), num(r.get(5)), num(r.get(6)));
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(o));
    }
}
