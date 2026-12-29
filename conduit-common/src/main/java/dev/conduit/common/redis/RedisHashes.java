package dev.conduit.common.redis;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次读很多个 hash 的几个字段。逐个 {@code HGETALL} 时，几万台设备要收发几万个应答，5 万台实测 0.5～3.3 秒；
 * 在 Redis 内批量读、合并成一个应答后约 0.3～0.5 秒。
 */
public final class RedisHashes {

    /** 每次读多少个：脚本执行期间 Redis 不处理别的命令，500 个约 4 毫秒，不影响入库。 */
    static final int BATCH = 500;
    /** 分隔符与「没有这个字段」的标记取控制字符，字段值里不会出现（IP、时间、来源标识）。 */
    private static final String FIELD = "\u001f";
    private static final String ROW = "\u001e";
    private static final String MISSING = "\u0000";

    private static final RedisScript<String> READ = RedisScript.of("""
            local rows = {}
            for i = 1, #KEYS do
                local v = redis.call('HMGET', KEYS[i], unpack(ARGV))
                for j = 1, #ARGV do
                    if not v[j] then v[j] = '\\0' end
                end
                rows[i] = table.concat(v, '\\31')
            end
            return table.concat(rows, '\\30')
            """, String.class);

    private RedisHashes() {
    }

    /**
     * @param keys   hash 的键
     * @param fields 要读的字段；值中不得含控制字符
     * @return 与 keys 一一对应，每项按 fields 的顺序；没有的字段（或整个 hash 不存在）为 null
     */
    public static List<String[]> read(StringRedisTemplate redis, List<String> keys, String... fields) {
        List<String[]> result = new ArrayList<>(keys.size());
        for (int from = 0; from < keys.size(); from += BATCH) {
            List<String> batch = keys.subList(from, Math.min(keys.size(), from + BATCH));
            String text = redis.execute(READ, batch, (Object[]) fields);
            String[] rows = text.split(ROW, -1);
            if (rows.length != batch.size()) {
                throw new IllegalStateException("Unexpected reply: " + rows.length + " rows for " + batch.size() + " keys");
            }
            for (String row : rows) {
                String[] values = row.split(FIELD, -1);
                for (int i = 0; i < values.length; i++) {
                    if (MISSING.equals(values[i])) {
                        values[i] = null;
                    }
                }
                result.add(values);
            }
        }
        return result;
    }
}
