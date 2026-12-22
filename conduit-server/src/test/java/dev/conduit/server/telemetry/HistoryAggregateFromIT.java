package dev.conduit.server.telemetry;

import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.HistoryQueryBuilder.AggColumn;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.HistoryQueryBuilder.SqlQuery;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static dev.conduit.server.support.InfluxTestSupport.DATABASE;
import static dev.conduit.server.support.InfluxTestSupport.awaitCount;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * V0.6-C spike（spec 13.0）：在真实 InfluxDB 3.12.0 Core 上验证 {@link HistoryQueryBuilder#aggregateFrom} ——
 * date_bin 的原点以绑定参数 $origin 传入可用、桶按原点（含半小时时区的本地 0 点）对齐、count 与 avg/min/max 同句可用、
 * 状态列取桶内最后值。原点取「昨天」的本地 0 点：写入的点必须在保留期（30 天）内才能查到，不能用固定日期。
 */
class HistoryAggregateFromIT extends IntegrationTestBase {

    private static final Logger log = LoggerFactory.getLogger(HistoryAggregateFromIT.class);
    private static final long MINUTE = 60_000L;
    private static final long HOUR = 3_600_000L;

    @Autowired
    InfluxClient client;

    /** Asia/Kolkata 本地 0 点为 UTC xx:30：桶起点依次为原点、原点 + 1 小时，半点对齐。 */
    @Test
    void kolkataOriginAlignsHalfHour() {
        ZoneId kolkata = ZoneId.of("Asia/Kolkata");
        long origin = LocalDate.now(kolkata).minusDays(1).atStartOfDay(kolkata).toInstant().toEpochMilli();
        assertThat(Instant.ofEpochMilli(origin).atZone(ZoneOffset.UTC).getMinute()).isEqualTo(30);
        String dk = unique("dk");
        String f = unique("f_");
        write(dk, f, List.of(
                f + "=1.0 " + (origin + 10 * MINUTE),
                f + "=2.0 " + (origin + 40 * MINUTE),
                f + "=3.0 " + (origin + 70 * MINUTE)));
        awaitCount(client, dk, f, 3);

        List<Map<String, Object>> rows = run(dk, List.of(new AggColumn(f, false)), origin, origin + 2 * HOUR);

        assertThat(rows).hasSize(2);
        assertThat(InfluxTime.epochMillis(rows.get(0).get("t"))).isEqualTo(origin);
        assertThat(InfluxTime.epochMillis(rows.get(1).get("t"))).isEqualTo(origin + HOUR);
        assertThat(((Number) rows.get(0).get("n_0")).longValue()).isEqualTo(2);
        assertThat(((Number) rows.get(0).get("avg_0")).doubleValue()).isEqualTo(1.5);
        assertThat(((Number) rows.get(1).get("n_0")).longValue()).isEqualTo(1);
    }

    /** 同一桶内 1、2、6：count / avg / min / max 同一行输出。 */
    @Test
    void countAvgMinMaxSameRow() {
        long origin = LocalDate.now(ZoneOffset.UTC).minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
                .plusSeconds(8 * 3600).toEpochMilli();
        String dk = unique("dk");
        String f = unique("f_");
        write(dk, f, List.of(
                f + "=1.0 " + (origin + MINUTE),
                f + "=2.0 " + (origin + 2 * MINUTE),
                f + "=6.0 " + (origin + 3 * MINUTE)));
        awaitCount(client, dk, f, 3);

        List<Map<String, Object>> rows = run(dk, List.of(new AggColumn(f, false)), origin, origin + HOUR);

        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(InfluxTime.epochMillis(row.get("t"))).isEqualTo(origin);
            assertThat(((Number) row.get("n_0")).longValue()).isEqualTo(3);
            assertThat(((Number) row.get("avg_0")).doubleValue()).isEqualTo(3.0);
            assertThat(((Number) row.get("min_0")).doubleValue()).isEqualTo(1.0);
            assertThat(((Number) row.get("max_0")).doubleValue()).isEqualTo(6.0);
        });
    }

    /** count(列) 只计该测点有值的行：同一桶里只有另一字段的行不改变 n（周 / 月报加权平均依赖它）。 */
    @Test
    void countIgnoresRowsWithoutTheProperty() {
        long origin = LocalDate.now(ZoneOffset.UTC).minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
                .plusSeconds(10 * 3600).toEpochMilli();
        String dk = unique("dk");
        String f = unique("f_");
        String g = unique("g_");
        write(dk, f, List.of(
                f + "=4.0 " + (origin + MINUTE),
                f + "=8.0 " + (origin + 2 * MINUTE),
                g + "=1.0 " + (origin + 3 * MINUTE)));
        awaitCount(client, dk, f, 2);
        awaitCount(client, dk, g, 1);

        List<Map<String, Object>> rows = run(dk, List.of(new AggColumn(f, false)), origin, origin + HOUR);

        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(((Number) row.get("n_0")).longValue()).isEqualTo(2);
            assertThat(((Number) row.get("avg_0")).doubleValue()).isEqualTo(6.0);
        });
    }

    /** 布尔状态列取桶内时间最大的值，与写入顺序无关。 */
    @Test
    void booleanLast() {
        long origin = LocalDate.now(ZoneOffset.UTC).minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
                .plusSeconds(9 * 3600).toEpochMilli();
        String dk = unique("dk");
        String on = unique("on");
        write(dk, on, List.of(
                on + "=false " + (origin + 50 * MINUTE),
                on + "=true " + (origin + 5 * MINUTE),
                on + "=true " + (origin + HOUR + 5 * MINUTE),
                on + "=false " + (origin + HOUR + MINUTE)));
        awaitCount(client, dk, on, 4);

        List<Map<String, Object>> rows = run(dk, List.of(new AggColumn(on, true)), origin, origin + 2 * HOUR);

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("last_0")).isEqualTo(false);
        assertThat(rows.get(1).get("last_0")).isEqualTo(true);
    }

    private void write(String deviceKey, String field, List<String> fieldsAndTs) {
        List<String> lines = fieldsAndTs.stream()
                .map(l -> "property,tenant_id=7,product_key=pk-agg,device_key=" + deviceKey + " " + l)
                .toList();
        assertThat(client.writeLines(DATABASE, lines)).as("write %s", field).isEmpty();
    }

    private List<Map<String, Object>> run(String deviceKey, List<AggColumn> columns, long from, long to) {
        SqlQuery q = HistoryQueryBuilder.aggregateFrom(new Scope(7, "pk-agg", deviceKey, from, to), columns, 3600, from);
        long started = System.nanoTime();
        List<Map<String, Object>> rows = client.querySql(DATABASE, q.sql(), q.params());
        log.info("spike aggregateFrom took {} ms, sql: {}, origin: {}", (System.nanoTime() - started) / 1_000_000,
                q.sql(), q.params().get("origin"));
        return rows;
    }
}
