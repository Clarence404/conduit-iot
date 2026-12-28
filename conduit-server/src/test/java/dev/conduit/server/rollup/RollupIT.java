package dev.conduit.server.rollup;

import dev.conduit.server.device.DeviceDtos.DeviceView;
import dev.conduit.server.pipeline.TelemetryIngestor;
import dev.conduit.server.rollup.HourlyHistory.Hourly;
import dev.conduit.server.support.IntegrationTestBase;
import dev.conduit.server.telemetry.HistoryDtos.HistoryView;
import dev.conduit.server.telemetry.HistoryDtos.Mode;
import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryQueryBuilder.AggColumn;
import dev.conduit.server.telemetry.HistoryQueryBuilder.Scope;
import dev.conduit.server.telemetry.HistoryQueryBuilder.SqlQuery;
import dev.conduit.server.telemetry.HistoryRequest;
import dev.conduit.server.telemetry.HistoryService;
import dev.conduit.server.telemetry.InfluxClient;
import dev.conduit.server.telemetry.InfluxProperties;
import dev.conduit.server.telemetry.InfluxSchema;
import dev.conduit.server.telemetry.InfluxTime;
import dev.conduit.server.telemetry.TelemetryPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.conduit.server.support.InfluxTestSupport.DATABASE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 小时汇总对真实时序库的集成测试。核心断言：用汇总拼出来的结果，与直接对原始数据聚合的结果逐点相同。
 * 日子取最近几天（须在 30 天保留期内）；每个用例自建设备与测点。
 */
class RollupIT extends IntegrationTestBase {

    static final RollupProperties PROPS = new RollupProperties(true, false, Duration.ofSeconds(60), Duration.ofMinutes(30),
            Duration.ZERO, Duration.ZERO, 40, 2, 200);

    @Autowired
    InfluxClient client;
    @Autowired
    InfluxProperties influx;
    @Autowired
    InfluxSchema schema;
    @Autowired
    LateData late;
    @Autowired
    TelemetryIngestor ingestor;
    @Autowired
    Clock clock;

    RollupStore store;
    RollupWorker worker;
    HourlyHistory history;

    final String device = unique("dk");
    final String temp = unique("t_");
    final String count = unique("c_");
    final String on = unique("b_");
    final String state = unique("e_");
    final List<AggColumn> columns = List.of(new AggColumn(temp, false), new AggColumn(count, false), new AggColumn(on, true),
            new AggColumn(state, true));
    long today;

    @BeforeEach
    void setUp() {
        store = new RollupStore(client, influx, late, clock);
        worker = new RollupWorker(store, late, schema, PROPS, clock);
        history = new HourlyHistory(store, late, schema, PROPS);
        today = RollupTime.dayOf(clock.millis());
        reset();
    }

    /** 各用例共用一个时序库：让之前算好的日子全部作废。 */
    @AfterEach
    void reset() {
        redis.delete(redis.keys(LateData.PREFIX + "*"));
        redis.opsForValue().set(LateData.REBUILD_BEFORE, Long.toString(clock.millis() + 1));
        try {
            Thread.sleep(3);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private TelemetryPoint point(long ts, Map<String, Object> fields) {
        return new TelemetryPoint(7, "pk-rollup", device, ts, fields);
    }

    /** 从 days 天前到现在的数据：间隔不匀、有几小时没有数据、各测点不一定都有，含 0 与负数。 */
    private void seed(int days) {
        seed(days, 900_000);
    }

    private void seed(int days, int spread) {
        Random r = new Random(42);
        List<TelemetryPoint> points = new ArrayList<>();
        for (long ts = RollupTime.dayStart(today - days); ts < clock.millis(); ts += 60_000 + r.nextInt(spread)) {
            if (ts / RollupTime.HOUR % 7 == 3) {
                continue;
            }
            Map<String, Object> f = new HashMap<>();
            if (r.nextInt(4) > 0) {
                f.put(temp, r.nextInt(5) == 0 ? 0.0 : Math.round(r.nextGaussian() * 1000) / 10.0);
            }
            if (r.nextInt(3) > 0) {
                f.put(count, (long) r.nextInt(100) - 50);
            }
            if (r.nextInt(5) == 0) {
                f.put(on, r.nextBoolean());
            }
            f.put(state, (long) r.nextInt(3));
            points.add(point(ts, f));
        }
        ingestor.write(points);
        late.clear(today - days);
    }

    private Scope scope(long from, long to) {
        return new Scope(7, "pk-rollup", device, from, to);
    }

    private Hourly query(long from, long to) {
        return history.query(scope(from, to), columns).orElseThrow();
    }

    /** 与直接聚合原始数据逐点比较：1 小时与 3 小时两种桶。 */
    private void assertSameAsRaw(long from, long to) {
        for (long bucket : new long[]{3600, 10800}) {
            SqlQuery q = HistoryQueryBuilder.aggregate(scope(from, to), columns, bucket);
            List<Map<String, Object>> raw = client.querySql(DATABASE, q.sql(), q.params());
            List<Map<String, Object>> rows = query(from, to).rows(bucket);
            assertThat(rows).hasSameSizeAs(raw).isNotEmpty();
            for (int i = 0; i < raw.size(); i++) {
                Map<String, Object> e = raw.get(i);
                Map<String, Object> a = rows.get(i);
                assertThat(InfluxTime.epochMillis(a.get("t"))).isEqualTo(InfluxTime.epochMillis(e.get("t")));
                for (String key : List.of("n_0", "min_0", "max_0", "n_1", "min_1", "max_1", "n_2", "last_2", "n_3", "last_3",
                        "avg_0", "avg_1")) {
                    Object x = e.get(key);
                    if (x instanceof Number n) {
                        assertThat(((Number) a.get(key)).doubleValue()).as("%s@%s", key, e.get("t")).isCloseTo(n.doubleValue(), within(1e-9));
                    } else {
                        assertThat(a.get(key)).as("%s@%s", key, e.get("t")).isEqualTo(x);
                    }
                }
            }
        }
    }

    private void compute(long day) {
        assertThat(worker.day(day, () -> true)).isTrue();
    }

    @Test
    void sameAsRawForWholeAndPartialHours() {
        seed(4);
        for (long d = today - 4; d < today; d++) {
            compute(d);
        }
        assertThat(store.doneDays()).containsKeys(today - 4, today - 1);

        assertSameAsRaw(RollupTime.dayStart(today - 4), clock.millis());
        assertSameAsRaw(RollupTime.dayStart(today - 3) + 20 * 60_000 + 123, RollupTime.dayStart(today - 1) + 5 * RollupTime.HOUR + 777);
        // 确实读了汇总：范围内的汇总行存在，且都记在当天开头的 24 秒里
        List<Map<String, Object>> stored = client.querySql(DATABASE, "SELECT DISTINCT time FROM property_hourly WHERE device_key = '"
                + device + "'");
        assertThat(stored).hasSizeGreaterThan(50).allSatisfy(row -> {
            long ts = InfluxTime.epochMillis(row.get("time"));
            assertThat(ts - RollupTime.dayStart(RollupTime.dayOf(ts))).isBetween(0L, 23_000L);
        });
    }

    /** 没算完的、缺一天的，照样完整：缺的部分现查。 */
    @Test
    void missingDaysAreReadFromRawData() {
        seed(3);
        compute(today - 3);
        compute(today - 1);

        assertSameAsRaw(RollupTime.dayStart(today - 3), clock.millis());
    }

    /** 补传：写入后立刻能看到，重算后仍一致且不再需要现查。 */
    @Test
    void lateDataShowsImmediatelyAndAfterRecompute() {
        seed(3);
        for (long d = today - 3; d < today; d++) {
            compute(d);
        }
        long day = today - 2;
        List<TelemetryPoint> backlog = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            backlog.add(point(RollupTime.dayStart(day) + 3 * RollupTime.HOUR + i * 200_000L + 7, Map.of(temp, 5000.5 + i, count, 9999L, state, 2L)));
        }
        ingestor.write(backlog);
        assertThat(late.pending(device, List.of(day - 1, day, day + 1))).containsExactly(day);
        assertSameAsRaw(RollupTime.dayStart(today - 3), clock.millis());

        assertThat(worker.late(day, () -> true)).isEqualTo(1);
        assertThat(late.pending(device, List.of(day))).isEmpty();
        assertSameAsRaw(RollupTime.dayStart(today - 3), clock.millis());
    }

    /** 重算期间又有补传：登记保留，下一轮再算，不会漏。 */
    @Test
    void writesDuringRecomputeAreNotLost() {
        seed(2);
        compute(today - 2);
        compute(today - 1);
        long ts = RollupTime.dayStart(today - 1) + 90_000;
        ingestor.write(List.of(point(ts, Map.of(temp, 1.0))));
        Map<String, String> taken = late.take(today - 1, 10);
        ingestor.write(List.of(point(ts + 1, Map.of(temp, 7777.0))));

        late.done(today - 1, taken);

        assertThat(late.pending(device, List.of(today - 1))).containsExactly(today - 1);
        assertSameAsRaw(RollupTime.dayStart(today - 2), clock.millis());
    }

    /** 算到一半停下（实例被杀）：没有标记，照常现查；重做后一致。 */
    @Test
    void interruptedDayIsNotUsedAndCanBeRedone() {
        seed(2);
        AtomicInteger steps = new AtomicInteger();
        assertThat(worker.day(today - 1, () -> steps.incrementAndGet() < 12)).isFalse();
        store.refresh();
        assertThat(store.doneDays()).doesNotContainKey(today - 1);
        assertSameAsRaw(RollupTime.dayStart(today - 2), clock.millis());

        compute(today - 1);
        assertSameAsRaw(RollupTime.dayStart(today - 2), clock.millis());
    }

    /** 恢复备份后：早于指定时刻算的一律不用。 */
    @Test
    void rebuildBeforeInvalidatesOlderRollups() {
        seed(1);
        compute(today - 1);
        redis.opsForValue().set(LateData.REBUILD_BEFORE, Long.toString(clock.millis() + 1));
        store.refresh();

        assertThat(store.doneDays()).isEmpty();
        assertSameAsRaw(RollupTime.dayStart(today - 1), clock.millis());
    }

    /** 每小时至多一条的设备：由汇总还原出每条的原值与时刻。 */
    @Test
    void sparseDevicesKeepTheirExactPoints() {
        long day = today - 2;
        List<TelemetryPoint> points = new ArrayList<>();
        for (int h = 0; h < 24; h += 2) {
            points.add(point(RollupTime.dayStart(day) + h * RollupTime.HOUR + 754_321, Map.of(temp, h + 0.25)));
        }
        ingestor.write(points);
        compute(day);

        Hourly result = history.query(scope(RollupTime.dayStart(day), RollupTime.dayStart(day + 1)),
                List.of(new AggColumn(temp, false))).orElseThrow();

        assertThat(result.oneEachHour()).isTrue();
        assertThat(result.maxCount()).isEqualTo(12);
        assertThat(result.hours().values()).extracting(c -> c[0].lastTs()).containsExactlyElementsOf(points.stream().map(TelemetryPoint::ts).toList());
        assertThat(result.hours().values()).extracting(c -> c[0].last()).containsExactlyElementsOf(
                points.stream().map(p -> p.fields().get(temp)).toList());
    }

    /** 时序库内存不够、大查询中途断开：切小后算出的结果仍与原始数据一致。整天与补传两条路都验证。 */
    @Test
    void splitsQueriesThatDoNotFit() {
        seed(2);
        AtomicInteger failures = new AtomicInteger();
        RollupStore tight = new RollupStore(client, influx, late, clock) {
            @Override
            List<Map<String, Object>> query(SqlQuery q) {
                long span = InfluxTime.epochMillis(q.params().get("to")) - InfluxTime.epochMillis(q.params().get("from"));
                if (q.sql().contains("FROM property ") && (span > 600_000 || q.sql().contains(" AS n1"))) {
                    failures.incrementAndGet();
                    throw new UncheckedIOException(new IOException("chunked transfer encoding, state: READING_LENGTH"));
                }
                return super.query(q);
            }
        };
        RollupWorker split = new RollupWorker(tight, late, schema, PROPS, clock);
        assertThat(split.day(today - 2, () -> true)).isTrue();
        assertThat(split.day(today - 1, () -> true)).isTrue();
        assertThat(failures.get()).isPositive();
        store.refresh();
        assertSameAsRaw(RollupTime.dayStart(today - 2), RollupTime.dayStart(today));

        ingestor.write(List.of(point(RollupTime.dayStart(today - 1) + 5 * RollupTime.HOUR + 1, Map.of(temp, 9999.0))));
        failures.set(0);
        assertThat(split.late(today - 1, () -> true)).isEqualTo(1);
        assertThat(failures.get()).isPositive();
        assertSameAsRaw(RollupTime.dayStart(today - 2), RollupTime.dayStart(today));
    }

    /** 走曲线查询服务：7 天密集数据为每小时一个点，与现查一致；稀疏数据仍为原始点。 */
    @Test
    void chartsUseTheRollup() {
        seed(7, 240_000);
        for (long d = today - 7; d < today; d++) {
            compute(d);
        }
        HistoryService withRollup = new HistoryService(client, schema, influx, history);
        HistoryService rawOnly = new HistoryService(client, schema, influx);
        DeviceView view = new DeviceView(device, "测试设备", "pk-rollup", "ENABLED", true, null, null);
        long to = clock.millis();
        HistoryRequest dense = new HistoryRequest(List.of(temp, count), to - 7 * RollupTime.DAY, to);

        HistoryView a = withRollup.query(7, view, Map.of(), dense);
        HistoryView b = rawOnly.query(7, view, Map.of(), dense);

        assertThat(a.bucketMs()).isEqualTo(3_600_000L).isEqualTo(b.bucketMs());
        for (int s = 0; s < 2; s++) {
            assertThat(a.series().get(s).points()).hasSameSizeAs(b.series().get(s).points()).hasSizeBetween(168, 170);
            for (int i = 0; i < b.series().get(s).points().size(); i++) {
                List<Object> x = a.series().get(s).points().get(i);
                List<Object> y = b.series().get(s).points().get(i);
                assertThat(x.get(0)).isEqualTo(y.get(0));
                for (int v = 1; v < 4; v++) {
                    if (y.get(v) == null) {
                        assertThat(x.get(v)).isNull();
                    } else {
                        assertThat(((Number) x.get(v)).doubleValue()).isCloseTo(((Number) y.get(v)).doubleValue(), within(1e-9));
                    }
                }
            }
        }

        // 稀疏：某一天每两小时一条
        String rare = unique("r_");
        List<TelemetryPoint> points = new ArrayList<>();
        for (int h = 0; h < 24; h += 2) {
            points.add(point(RollupTime.dayStart(today - 3) + h * RollupTime.HOUR + 99_001, Map.of(rare, h * 1.5)));
        }
        ingestor.write(points);
        assertThat(worker.late(today - 3, () -> true)).isEqualTo(1);
        HistoryView sparse = withRollup.query(7, view, Map.of(), new HistoryRequest(List.of(rare), to - 7 * RollupTime.DAY, to));
        assertThat(sparse.bucketMs()).isNull();
        assertThat(sparse.series().getFirst().mode()).isEqualTo(Mode.RAW);
        assertThat(sparse.series().getFirst().points()).containsExactlyElementsOf(points.stream()
                .map(p -> List.<Object>of(p.ts(), p.fields().get(rare))).toList());
    }

    /** 今天的数据不登记，也就不访问 Redis。 */
    @Test
    void todaysDataIsNotMarked() {
        ingestor.write(List.of(point(clock.millis(), Map.of(temp, 1.0))));

        assertThat(redis.keys(LateData.PREFIX + "*")).isEmpty();
        assertThat(Set.copyOf(store.doneDays().keySet())).doesNotContain(today);
    }
}
