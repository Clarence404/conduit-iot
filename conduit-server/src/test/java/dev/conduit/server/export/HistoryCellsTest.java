package dev.conduit.server.export;

import dev.conduit.server.web.TestErrorMessages;
import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryService.Resolved;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.PropertySpec;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link HistoryCells}（V0.6-B spec 4.4，V0.6-C spec 3.4 由 {@code HistoryExportTest} 迁出）：列头、单元格取值、数值格式与
 * 测点在查询列中的位置。
 */
class HistoryCellsTest {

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
        assertThat(HistoryCells.header(List.of(PAC, STATE, ON, GHOST), false, TestErrorMessages.zh())).containsExactly(
                "时间", "交流功率[pac](kW)", "运行状态[st]", "运行状态[st] 名称", "开关[on]", "ghost");
    }

    @Test
    void aggregateHeaderSplitsNumericIntoAvgMinMax() {
        assertThat(HistoryCells.header(List.of(PAC, STATE, ON), true, TestErrorMessages.zh())).containsExactly(
                "时间", "交流功率[pac](kW) 平均", "交流功率[pac](kW) 最小", "交流功率[pac](kW) 最大",
                "运行状态[st]", "运行状态[st] 名称", "开关[on]");
    }

    @Test
    void rawCellsLeaveMissingEmptyAndKeepZero() {
        List<Resolved> props = List.of(PAC, STATE, ON, GHOST);
        int[] index = {0, 1, 2, -1};
        Map<String, Object> row = new HashMap<>();
        row.put(HistoryQueryBuilder.valueAlias(0), 0.0);
        row.put(HistoryQueryBuilder.valueAlias(1), 1);
        row.put(HistoryQueryBuilder.valueAlias(2), false);
        assertThat(HistoryCells.cells(props, index, false, row))
                .containsExactly("0", "1", "运行", "false", null);
        row.clear();
        row.put(HistoryQueryBuilder.valueAlias(0), null);
        row.put(HistoryQueryBuilder.valueAlias(1), 7);
        assertThat(HistoryCells.cells(props, index, false, row))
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
        assertThat(HistoryCells.cells(props, index, true, row))
                .containsExactly("2.5", "-1", "10000000", "0", "停机");
        assertThat(HistoryCells.cells(props, index, true, null))
                .containsExactly(null, null, null, null, null);
    }

    @Test
    void numbersAreWrittenWithoutRoundingOrExponent() {
        assertThat(HistoryCells.format(0.0)).isEqualTo("0");
        assertThat(HistoryCells.format(220.0)).isEqualTo("220");
        assertThat(HistoryCells.format(3.14159265358979)).isEqualTo("3.14159265358979");
        assertThat(HistoryCells.format(1.0E-5)).isEqualTo("0.00001");
        assertThat(HistoryCells.format(-5L)).isEqualTo("-5");
        assertThat(HistoryCells.format(true)).isEqualTo("true");
        assertThat(HistoryCells.format(null)).isNull();
        assertThat(Arrays.asList(HistoryCells.format(Double.NaN))).containsExactly("NaN");
    }


    @Test
    void presentIndexMarksMissingColumnsAsMinusOne() {
        assertThat(HistoryCells.presentIndex(List.of(PAC, GHOST, STATE, ON))).containsExactly(0, -1, 1, 2);
        assertThat(HistoryCells.presentIndex(List.of(GHOST))).containsExactly(-1);
        assertThat(HistoryCells.presentIndex(List.of())).isEmpty();
    }

    @Test
    void titleAndEnumName() {
        assertThat(HistoryCells.title(PAC)).isEqualTo("交流功率[pac](kW)");
        assertThat(HistoryCells.title(GHOST)).isEqualTo("ghost");
        assertThat(HistoryCells.enumName(STATE.spec(), 1)).isEqualTo("运行");
        assertThat(HistoryCells.enumName(STATE.spec(), 1.5)).isNull();
        assertThat(HistoryCells.enumName(STATE.spec(), 9)).isNull();
        assertThat(HistoryCells.enumName(null, 1)).isNull();
    }
}
