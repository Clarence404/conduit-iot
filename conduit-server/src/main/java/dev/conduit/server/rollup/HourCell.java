package dev.conduit.server.rollup;

/**
 * 一个测点一小时（或合并后的一段时间）的汇总。没有数据的不建对象，不用 0 表示缺测。
 *
 * @param n      条数，大于 0
 * @param sum    合计；开关量为 null
 * @param min    最小值（整数测点为 Long，其余 Double）；开关量为 null
 * @param max    最大值，同上
 * @param last   最后一条的值
 * @param lastTs 最后一条的时刻（毫秒）
 */
public record HourCell(long n, Double sum, Number min, Number max, Object last, long lastTs) {

    /** 与另一段合并；平均值由合计与条数得出，因此合并后仍然准确。 */
    public HourCell plus(HourCell o) {
        HourCell later = o.lastTs >= lastTs ? o : this;
        return new HourCell(n + o.n, sum == null || o.sum == null ? null : sum + o.sum, pick(min, o.min, true),
                pick(max, o.max, false), later.last, later.lastTs);
    }

    private static Number pick(Number a, Number b, boolean smaller) {
        if (a == null || b == null) {
            return null;
        }
        int c = a instanceof Long x && b instanceof Long y ? Long.compare(x, y)
                : Double.compare(a.doubleValue(), b.doubleValue());
        return (c <= 0) == smaller ? a : b;
    }
}
