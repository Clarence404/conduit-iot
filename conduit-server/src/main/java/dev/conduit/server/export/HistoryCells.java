package dev.conduit.server.export;

import dev.conduit.server.web.Localized;
import dev.conduit.server.telemetry.HistoryQueryBuilder;
import dev.conduit.server.telemetry.HistoryService.Resolved;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.PropertySpec;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 历史数据 CSV 的列头与单元格（V0.6-B spec 4.4；V0.6-C spec 3.4 由 {@link HistoryExporter} 移出，供历史导出与遥测报表共用）。
 * 纯函数，无状态。缺测一律为空单元格、不写 0；数值写存储值的完整十进制；枚举另附名称列。
 */
public final class HistoryCells {

    private HistoryCells() {
    }

    /**
     * 每个测点在查询列中的位置（即查询别名序号）：按顺序只给存在的测点（{@link Resolved#exists()}）编号，不存在的为 -1（整列为空）。
     *
     * @param props 按请求顺序的测点
     * @return 与 {@code props} 等长的数组
     */
    public static int[] presentIndex(List<Resolved> props) {
        int[] index = new int[props.size()];
        int next = 0;
        for (int i = 0; i < props.size(); i++) {
            index[i] = props.get(i).exists() ? next++ : -1;
        }
        return index;
    }

    /**
     * 列头：{@code 时间}，然后每个测点 {@code <名称>[<标识>](<单位>)}（无单位省略括号；没有物模型时只写标识）。
     * 聚合时数值测点（含类型未知的）拆为「 平均」「 最小」「 最大」三列；枚举另附「 名称」列（原始与聚合相同）；布尔一列。
     *
     * @param props     按请求顺序的测点
     * @param aggregate 是否聚合
     * @param t         列名语言
     */
    public static List<String> header(List<Resolved> props, boolean aggregate, Localized t) {
        List<String> header = new ArrayList<>();
        header.add(t.get("csv.history.time"));
        for (Resolved r : props) {
            String title = title(r);
            if (aggregate && !r.state()) {
                header.add(t.get("csv.history.avg", title));
                header.add(t.get("csv.history.min", title));
                header.add(t.get("csv.history.max", title));
            } else {
                header.add(title);
                if (r.dataType() == DataType.ENUM) {
                    header.add(t.get("csv.history.label", title));
                }
            }
        }
        return header;
    }

    /**
     * 一行的测点单元格（不含时间列），列顺序同 {@link #header}。
     *
     * @param props     按请求顺序的测点
     * @param index     每个测点在查询列中的位置（别名序号），列不存在为 -1（整列为空）
     * @param aggregate 是否聚合
     * @param row       查询结果行；null 表示该时刻 / 桶没有任何样本（全部为空）
     */
    public static List<String> cells(List<Resolved> props, int[] index, boolean aggregate, Map<String, Object> row) {
        List<String> cells = new ArrayList<>();
        for (int i = 0; i < props.size(); i++) {
            Resolved r = props.get(i);
            int q = index[i];
            boolean has = row != null && q >= 0;
            if (aggregate && !r.state()) {
                cells.add(has ? format(row.get(HistoryQueryBuilder.avgAlias(q))) : null);
                cells.add(has ? format(row.get(HistoryQueryBuilder.minAlias(q))) : null);
                cells.add(has ? format(row.get(HistoryQueryBuilder.maxAlias(q))) : null);
                continue;
            }
            Object value = !has ? null
                    : row.get(aggregate ? HistoryQueryBuilder.lastAlias(q) : HistoryQueryBuilder.valueAlias(q));
            cells.add(format(value));
            if (r.dataType() == DataType.ENUM) {
                cells.add(enumName(r.spec(), value));
            }
        }
        return cells;
    }

    /**
     * 单元格取值：null 为空单元格（缺测不写 0）；布尔 true / false；浮点按存储值写出完整十进制（不舍入、不用科学计数法，
     * 去掉末尾的 0，如 220.0 → 220、1.0E-5 → 0.00001），NaN / 无穷原样；整数原样。
     */
    public static String format(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Double || value instanceof Float) {
            double d = ((Number) value).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return String.valueOf(d);
            }
            return BigDecimal.valueOf(d).stripTrailingZeros().toPlainString();
        }
        return String.valueOf(value);
    }

    /** 枚举项名称；物模型缺失、值缺失、不是整数或物模型里没有该项时为 null。 */
    public static String enumName(PropertySpec spec, Object value) {
        if (spec == null || spec.enumLabels() == null || !(value instanceof Number n)) {
            return null;
        }
        double d = n.doubleValue();
        if (d != Math.rint(d)) {
            return null;
        }
        return spec.enumLabels().get(n.longValue());
    }

    /** 测点列标题：{@code <名称>[<标识>](<单位>)}，无单位省略括号，没有物模型或名称时只写标识。 */
    public static String title(Resolved r) {
        PropertySpec spec = r.spec();
        if (spec == null || spec.name() == null || spec.name().isBlank()) {
            return r.identifier();
        }
        String unit = spec.unit() == null || spec.unit().isBlank() ? "" : "(" + spec.unit() + ")";
        return spec.name() + "[" + r.identifier() + "]" + unit;
    }
}
