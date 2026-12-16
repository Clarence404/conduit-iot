package dev.conduit.server.export;

import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryService.Resolved;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.PropertySpec;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link HistoryExporter} 的纯函数部分（V0.6-B spec 4.4）：列头、桶参数、桶数预估与单元格取值。 */
class HistoryExportTest {

    private static final Resolved PAC = new Resolved("pac",
            new PropertySpec("pac", "交流功率", DataType.DOUBLE, "kW", null, null, 2, Map.of()), DataType.DOUBLE,
            false, true);
    private static final Resolved STATE;
    private static final Resolved ON = new Resolved("on",
            new PropertySpec("on", "开关", DataType.BOOL, null, null, null, null, Map.of()), DataType.BOOL, true, true);
    /** 既无物模型、列也不存在：类型未知，按数值处理（与历史曲线一致）。 */
    private static final Resolved GHOST = new Resolved("ghost", null, null, false, false);

    static {
        Map<Long, String> labels = new LinkedHashMap<>();
        labels.put(0L, "停机");
        labels.put(1L, "运行");
        STATE = new Resolved("st", new PropertySpec("st", "运行状态", DataType.ENUM, null, null, null, null, labels),
                DataType.ENUM, true, true);
    }

    @Test
    void rawHeaderUsesNameIdentifierAndUnit() {
        assertThat(HistoryExporter.header(List.of(PAC, STATE, ON, GHOST), false)).containsExactly(
                "时间", "交流功率[pac](kW)", "运行状态[st]", "运行状态[st] 名称", "开关[on]", "ghost");
    }

    @Test
    void aggregateHeaderSplitsNumericIntoAvgMinMax() {
        assertThat(HistoryExporter.header(List.of(PAC, STATE, ON), true)).containsExactly(
                "时间", "交流功率[pac](kW) 平均", "交流功率[pac](kW) 最小", "交流功率[pac](kW) 最大",
                "运行状态[st]", "运行状态[st] 名称", "开关[on]");
    }

    @Test
    void bucketParameter() {
        assertThat(HistoryExporter.parseBucket(null)).isNull();
        assertThat(HistoryExporter.parseBucket("")).isNull();
        assertThat(HistoryExporter.parseBucket("raw")).isNull();
        assertThat(HistoryExporter.parseBucket("1m")).isEqualTo(Duration.ofMinutes(1));
        assertThat(HistoryExporter.parseBucket("5m")).isEqualTo(Duration.ofMinutes(5));
        assertThat(HistoryExporter.parseBucket("15m")).isEqualTo(Duration.ofMinutes(15));
        assertThat(HistoryExporter.parseBucket("1h")).isEqualTo(Duration.ofHours(1));
        assertThat(HistoryExporter.parseBucket("1d")).isEqualTo(Duration.ofDays(1));
        for (String bad : new String[]{"2m", "RAW", "1M", "60s", " 1m"}) {
            assertThatThrownBy(() -> HistoryExporter.parseBucket(bad)).isInstanceOfSatisfying(ApiException.class, e -> {
                assertThat(e.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(e.code()).isEqualTo("INVALID_BUCKET");
            });
        }
    }

    @Test
    void estimateBucketsCountsFromTheFlooredFirstBucket() {
        assertThat(HistoryExporter.estimateBuckets(0, 86_400_000, Duration.ofMinutes(15))).isEqualTo(96);
        // 起点不在桶边界：首桶从 0 起，[0, 3_600_001) 共 13 个 5 分钟桶
        assertThat(HistoryExporter.estimateBuckets(1, 3_600_001, Duration.ofMinutes(5))).isEqualTo(13);
        assertThat(HistoryExporter.estimateBuckets(60_000, 120_000, Duration.ofMinutes(1))).isEqualTo(1);
        assertThat(HistoryExporter.estimateBuckets(0, 30L * 86_400_000, Duration.ofDays(1))).isEqualTo(30);
    }

    @Test
    void rawCellsLeaveMissingEmptyAndKeepZero() {
        List<Resolved> props = List.of(PAC, STATE, ON, GHOST);
        int[] index = {0, 1, 2, -1};
        Map<String, Object> row = new HashMap<>();
        row.put(HistoryQueryBuilder.valueAlias(0), 0.0);
        row.put(HistoryQueryBuilder.valueAlias(1), 1);
        row.put(HistoryQueryBuilder.valueAlias(2), false);
        assertThat(HistoryExporter.cells(props, index, false, row))
                .containsExactly("0", "1", "运行", "false", null);
        row.clear();
        row.put(HistoryQueryBuilder.valueAlias(0), null);
        row.put(HistoryQueryBuilder.valueAlias(1), 7);
        assertThat(HistoryExporter.cells(props, index, false, row))
                .as("unknown enum value has no name; missing cells are empty, not 0")
                .containsExactly(null, "7", null, null, null);
    }

    @Test
    void aggregateCellsAndEmptyBucket() {
        List<Resolved> props = List.of(PAC, STATE);
        int[] index = {0, 1};
        Map<String, Object> row = new HashMap<>();
        row.put(HistoryQueryBuilder.avgAlias(0), 2.5);
        row.put(HistoryQueryBuilder.minAlias(0), -1);
        row.put(HistoryQueryBuilder.maxAlias(0), 1.0E7);
        row.put(HistoryQueryBuilder.lastAlias(1), 0);
        assertThat(HistoryExporter.cells(props, index, true, row))
                .containsExactly("2.5", "-1", "10000000", "0", "停机");
        assertThat(HistoryExporter.cells(props, index, true, null))
                .containsExactly(null, null, null, null, null);
    }

    @Test
    void numbersAreWrittenWithoutRoundingOrExponent() {
        assertThat(HistoryExporter.format(0.0)).isEqualTo("0");
        assertThat(HistoryExporter.format(220.0)).isEqualTo("220");
        assertThat(HistoryExporter.format(3.14159265358979)).isEqualTo("3.14159265358979");
        assertThat(HistoryExporter.format(1.0E-5)).isEqualTo("0.00001");
        assertThat(HistoryExporter.format(-5L)).isEqualTo("-5");
        assertThat(HistoryExporter.format(true)).isEqualTo("true");
        assertThat(HistoryExporter.format(null)).isNull();
        assertThat(Arrays.asList(HistoryExporter.format(Double.NaN))).containsExactly("NaN");
    }
}
