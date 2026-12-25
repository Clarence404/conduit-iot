package dev.conduit.server.forward;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.forward.ForwardFilters.Filter;
import dev.conduit.server.rules.runtime.CheckpointTap;
import dev.conduit.server.rules.runtime.DeviceEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 取数：筛选、缺测、分批与清空。 */
class ForwardTapTest {

    private final ForwardFilters filters = mock(ForwardFilters.class);
    private final DeviceScopeCache scopes = mock(DeviceScopeCache.class);
    private final ForwardTap tap = new ForwardTap(filters, scopes, new ObjectMapper());
    private CheckpointTap.Session session;

    @BeforeEach
    void setUp() {
        when(filters.of(anyLong())).thenReturn(List.of());
        when(scopes.of(1, "d1")).thenReturn(new DeviceScope(9, 2, 3, ZoneOffset.UTC, "ENABLED", "ACTIVE", "1号逆变器"));
        session = tap.open();
    }

    private static Filter filter(long id, String product, Set<String> properties, Long project, Long site) {
        return new Filter(id, 1, product, properties, project, site);
    }

    private static DeviceEvent event(MessageType type, long ts, Map<String, Object> values) {
        return new DeviceEvent("1-0", 1, "pk", "d1", type, ts, ts, values, false);
    }

    /** 落库的行：{正文, 字节, 条数, 起, 止, 转发 id}。 */
    private List<Object[]> rows() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        session.prepare().accept(jdbc);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Object[]>> rows = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(anyString(), rows.capture());
        return rows.getValue();
    }

    private static List<String> records(Object[] row) {
        return ForwardBody.unpack((byte[]) row[0]);
    }

    /** 产品、测点、项目、站点都匹配才转发；所选测点一个都没有时不产生数据，缺的测点不出现。 */
    @Test
    void selectsMatchingDataOnly() {
        when(filters.of(1)).thenReturn(List.of(filter(1, null, Set.of(), null, null), filter(2, "pk", Set.of("pac", "eday"), null, null),
                filter(3, "other", Set.of(), null, null), filter(4, "pk", Set.of("temp"), null, null),
                filter(5, null, Set.of(), 2L, null), filter(6, null, Set.of(), 99L, null), filter(7, null, Set.of(), null, 3L),
                filter(8, null, Set.of(), null, 99L)));
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("pac", 0.0);
        values.put("state", "运行\n中");
        session.accept(event(MessageType.PROPERTY, 1000, values));

        List<Object[]> rows = rows();
        assertThat(rows).extracting(r -> r[5]).containsExactly(1L, 2L, 5L, 7L);
        assertThat(records(rows.get(0))).containsExactly("{\"deviceKey\":\"d1\",\"deviceName\":\"1号逆变器\",\"productKey\":\"pk\","
                + "\"ts\":1000,\"values\":{\"pac\":0.0,\"state\":\"运行\\n中\"}}");
        assertThat(records(rows.get(1)).getFirst()).endsWith("\"values\":{\"pac\":0.0}}");
    }

    /** 上下线等其他消息不转发；没有转发时不查设备、不写库。 */
    @Test
    void ignoresOtherMessagesAndTenants() {
        session.accept(event(MessageType.PROPERTY, 1, Map.of("p", 1)));
        verify(scopes, never()).of(anyLong(), anyString());
        when(filters.of(1)).thenReturn(List.of(filter(1, null, Set.of(), null, null)));
        session.accept(event(MessageType.PRESENCE_CONNECTED, 1, Map.of()));
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        session.prepare().accept(jdbc);
        verify(jdbc, never()).batchUpdate(anyString(), any(List.class));
        assertThat(session.full()).isFalse();
    }

    /** 每批最多 500 条、1 MB；时间段取这批的最早与最晚；离谱的设备时间不会让写库失败。 */
    @Test
    void splitsIntoBatches() {
        when(filters.of(1)).thenReturn(List.of(filter(1, null, Set.of(), null, null)));
        for (int i = 0; i < 501; i++) {
            session.accept(event(MessageType.PROPERTY, 5000 - i, Map.of("p", i)));
        }
        List<Object[]> rows = rows();
        assertThat(rows).extracting(r -> r[2]).containsExactly(500, 1);
        assertThat(rows.getFirst()[3]).isEqualTo(new java.sql.Timestamp(4501));
        assertThat(rows.getFirst()[4]).isEqualTo(new java.sql.Timestamp(5000));

        session.clear();
        String big = "x".repeat(600 * 1024);
        session.accept(event(MessageType.PROPERTY, Long.MAX_VALUE, Map.of("t", big)));
        session.accept(event(MessageType.PROPERTY, 1, Map.of("t", big)));
        rows = rows();
        assertThat(rows).extracting(r -> r[2]).containsExactly(1, 1);
        session.clear();
        session.accept(event(MessageType.PROPERTY, Long.MAX_VALUE, Map.of("t", big)));
        session.accept(event(MessageType.PROPERTY, 1, Map.of("t", 1)));
        session.accept(event(MessageType.PROPERTY, 2, Map.of("t", 2)));
        rows = rows();
        assertThat(rows).as("很大的一条单独成批").extracting(r -> r[2]).containsExactly(1, 2);
        assertThat(((java.sql.Timestamp) rows.getFirst()[4]).toInstant().toString()).startsWith("9999-");
    }

    /** 攒满 8 MB 提前存档；清空后重新计。 */
    @Test
    void asksForEarlyCheckpointWhenFull() {
        when(filters.of(1)).thenReturn(List.of(filter(1, null, Set.of(), null, null)));
        String big = "x".repeat(1024 * 1024);
        for (int i = 0; i < 7; i++) {
            session.accept(event(MessageType.PROPERTY, i, Map.of("t", big)));
        }
        assertThat(session.full()).isFalse();
        session.accept(event(MessageType.PROPERTY, 8, Map.of("t", big)));
        assertThat(session.full()).isTrue();
        session.clear();
        assertThat(session.full()).isFalse();
    }

    /** 查设备归属失败时抛出，让该流从存档重放，不能当作不匹配而漏掉。 */
    @Test
    void databaseErrorIsNotSwallowed() {
        when(filters.of(1)).thenReturn(List.of(filter(1, null, Set.of(), null, null)));
        when(scopes.of(1, "d1")).thenThrow(new org.springframework.dao.QueryTimeoutException("db"));
        assertThatThrownBy(() -> session.accept(event(MessageType.PROPERTY, 1, Map.of("p", 1))))
                .isInstanceOf(org.springframework.dao.QueryTimeoutException.class);
    }
}
