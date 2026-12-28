package dev.conduit.server.rollup;

import dev.conduit.server.rollup.RollupSql.Column;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.InfluxClient;
import dev.conduit.server.telemetry.InfluxProperties;
import dev.conduit.server.telemetry.InfluxSchema.ColumnType;
import dev.conduit.server.telemetry.InfluxTime;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 重写过的汇总与标记：时序库在新数据落盘前会同时返回新旧两行（实测 InfluxDB 3 Core 3.12.0），不论先后都要取新的。
 */
class RollupStoreTest {

    private final InfluxClient client = mock(InfluxClient.class);
    private final InfluxProperties props = mock(InfluxProperties.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-28T04:00:00Z"), ZoneOffset.UTC);
    private final long day = RollupTime.dayOf(clock.millis()) - 3;
    private RollupStore store;

    private RollupStore store() {
        when(props.retention()).thenReturn("30d");
        when(props.database()).thenReturn("telemetry");
        return store = new RollupStore(client, props, mock(LateData.class), clock);
    }

    private Map<String, Object> cell(int hour, double sum, Long calculated) {
        Map<String, Object> r = new HashMap<>(Map.of("time", InfluxTime.iso(RollupTime.dayStart(day) + hour * 1000L), "point", "pac",
                "n", 2, "sum", sum, "fmin", 1.0, "fmax", 9.0, "flast", 5.0, "last_ts", 1L));
        if (calculated != null) {
            r.put("calc", calculated);
        }
        return r;
    }

    @Test
    void newestOfTwoVersionsWinsInAnyOrder() {
        when(client.querySql(anyString(), contains("property_hourly"), any())).thenReturn(
                List.of(cell(0, 10, 100L), cell(0, 20, 200L), cell(1, 21, 200L), cell(1, 11, 100L), cell(2, 12, null)));

        var cells = store().read(new Scope(7, "pk", "dk", 0, 0), List.of(new Column("pac", ColumnType.FLOAT)), day, day);

        assertThat(cells.values()).extracting(c -> c[0].sum()).containsExactly(20.0, 21.0, 12.0);
    }

    @Test
    void newestMarkerWinsInAnyOrder() {
        String at = InfluxTime.iso(RollupTime.dayStart(day));
        when(client.querySql(anyString(), contains("information_schema"))).thenReturn(List.of(Map.of("table_name", "property_hourly_day")));
        when(client.querySql(anyString(), contains("SELECT time, started"))).thenReturn(
                List.of(Map.of("time", at, "started", 500L), Map.of("time", at, "started", 400L)));

        assertThat(store().doneDays()).containsExactly(Map.entry(day, 500L));
    }
}
