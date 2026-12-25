package dev.conduit.server.forward;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.forward.ForwardFilters.Filter;
import dev.conduit.server.rules.runtime.CheckpointTap;
import dev.conduit.server.rules.runtime.DeviceEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 数据转发的取数（V0.7-B 第二批 spec 第 2 节）：规则运行时处理每条上报时挑出要转发的，随它的存档写成待发批次。
 * 只含通过物模型校验的测点；所选测点一个都没有上报时不产生数据，缺测的测点不出现、不补值。
 */
@Component
public class ForwardTap implements CheckpointTap {

    /** 一批最多的条数与（压缩前）字节数，也是一次 HTTP 请求的大小。 */
    static final int BATCH_RECORDS = 500;
    static final int BATCH_BYTES = 1024 * 1024;
    static final int LARGE_RECORD = BATCH_BYTES / 2;
    /** 一条流攒到这么多就提前存档。 */
    static final long SESSION_LIMIT = 8L * 1024 * 1024;
    /** 本实例全部流合计攒到这么多时，凡攒有数据的流都提前存档：流数多、同时追赶积压时不致耗尽内存。 */
    static final long TOTAL_LIMIT = 64L * 1024 * 1024;

    /** 转发刚被删除或停用时一行不写，不报错：否则存档失败，会连累同一条流上的告警。 */
    private static final String INSERT = """
            insert into data_forward_batch (tenant_id, forward_id, body, bytes, records, first_ts, last_ts, expires_at)
            select f.tenant_id, f.id, ?, ?, ?, ?, ?, now() + interval '72 hours'
              from data_forward f where f.id = ? and f.enabled for key share of f
            """;

    private final ForwardFilters filters;
    private final DeviceScopeCache scopes;
    private final ObjectMapper json;
    private final AtomicLong total = new AtomicLong();

    public ForwardTap(ForwardFilters filters, DeviceScopeCache scopes, ObjectMapper json) {
        this.filters = filters;
        this.scopes = scopes;
        this.json = json;
    }

    @Override
    public Session open() {
        return new Buffer();
    }

    /** 一条流攒下的数据，按转发分开。 */
    private final class Buffer implements Session {

        private final Map<Long, List<Item>> byForward = new LinkedHashMap<>();
        private long bytes;

        @Override
        public void accept(DeviceEvent e) {
            if (e.type() != MessageType.PROPERTY) {
                return;
            }
            DeviceScope scope = null;
            for (Filter f : filters.of(e.tenantId())) {
                if (f.productKey() != null && !f.productKey().equals(e.productKey())) {
                    continue;
                }
                Map<String, Object> values = select(e.properties(), f);
                if (values.isEmpty()) {
                    continue;
                }
                if (scope == null) {
                    scope = scopes.of(e.tenantId(), e.deviceKey());
                    if (scope == null) {
                        return; // 设备刚被删除
                    }
                }
                if (f.projectId() != null && f.projectId() != scope.projectId()
                        || f.siteId() != null && f.siteId() != scope.siteId()) {
                    continue;
                }
                byte[] record = record(e, scope.name(), values);
                byForward.computeIfAbsent(f.id(), k -> new ArrayList<>()).add(new Item(e.ts(), record));
                bytes += record.length;
                total.addAndGet(record.length);
            }
        }

        @Override
        public boolean full() {
            return bytes >= SESSION_LIMIT || bytes > 0 && total.get() >= TOTAL_LIMIT;
        }

        @Override
        public Consumer<JdbcTemplate> prepare() {
            List<Object[]> rows = new ArrayList<>();
            byForward.forEach((id, items) -> {
                List<byte[]> chunk = new ArrayList<>();
                long first = Long.MAX_VALUE;
                long last = Long.MIN_VALUE;
                int size = 0;
                for (Item item : items) {
                    // 很大的一条单独成批：对方可能因为它拒绝整批
                    if (!chunk.isEmpty() && (chunk.size() == BATCH_RECORDS || size + item.json().length > BATCH_BYTES
                            || item.json().length > LARGE_RECORD || size > LARGE_RECORD && chunk.size() == 1)) {
                        rows.add(row(id, chunk, first, last));
                        chunk = new ArrayList<>();
                        first = Long.MAX_VALUE;
                        last = Long.MIN_VALUE;
                        size = 0;
                    }
                    chunk.add(item.json());
                    size += item.json().length;
                    first = Math.min(first, item.ts());
                    last = Math.max(last, item.ts());
                }
                rows.add(row(id, chunk, first, last));
            });
            return jdbc -> {
                if (!rows.isEmpty()) {
                    jdbc.batchUpdate(INSERT, rows);
                }
            };
        }

        @Override
        public void clear() {
            byForward.clear();
            total.addAndGet(-bytes);
            bytes = 0;
        }
    }

    private record Item(long ts, byte[] json) {
    }

    private static Object[] row(long forwardId, List<byte[]> chunk, long first, long last) {
        byte[] body = ForwardBody.pack(chunk);
        return new Object[]{body, body.length, chunk.size(), time(first), time(last), forwardId};
    }

    /** 只用于显示的时间段；设备时钟错得离谱时夹到数据库能存的范围，不能让存档失败。数据里的 ts 保持原值。 */
    private static Timestamp time(long ts) {
        return new Timestamp(Math.clamp(ts, 0L, 253_402_300_799_000L));
    }

    private static Map<String, Object> select(Map<String, Object> all, Filter f) {
        if (f.properties().isEmpty()) {
            return all;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        all.forEach((k, v) -> {
            if (f.properties().contains(k)) {
                out.put(k, v);
            }
        });
        return out;
    }

    private byte[] record(DeviceEvent e, String name, Map<String, Object> values) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("deviceKey", e.deviceKey());
        r.put("deviceName", name);
        r.put("productKey", e.productKey());
        r.put("ts", e.ts());
        r.put("values", values);
        try {
            return json.writeValueAsBytes(r);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
