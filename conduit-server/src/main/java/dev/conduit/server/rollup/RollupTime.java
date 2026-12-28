package dev.conduit.server.rollup;

/**
 * 小时汇总的时刻换算，集中在这一处（设计第 2 节）。
 *
 * <p>「天」固定按 UTC+8 切分：凌晨汇总时正是国内的低谷。它只决定文件怎么分、什么时候算，不影响曲线，
 * 查询按小时取用。这个偏移不能改，改了已有的汇总就对不上了。
 *
 * <p><b>同一天的 24 条存在当天开头的 24 秒里</b>：第 h 小时记在「当天开始 + h 秒」。时序库每 10 分钟的数据一个文件，
 * 按真实时刻存会每小时一个文件，30 天 720 个，查询时间几乎都花在逐个打开文件上；这样存一天只有一个。
 */
public final class RollupTime {

    public static final long HOUR = 3_600_000L;
    public static final long DAY = 24 * HOUR;
    private static final long OFFSET = 8 * HOUR;

    private RollupTime() {
    }

    /** 时刻所在的天（自 1970 年起的序号，UTC+8）。 */
    public static long dayOf(long ts) {
        return Math.floorDiv(ts + OFFSET, DAY);
    }

    /** 一天的开始时刻（毫秒）。 */
    public static long dayStart(long day) {
        return day * DAY - OFFSET;
    }

    /** 时刻所在小时的开始。 */
    public static long hourFloor(long ts) {
        return Math.floorDiv(ts, HOUR) * HOUR;
    }

    /** 不早于该时刻的第一个整点。 */
    public static long hourCeil(long ts) {
        return hourFloor(ts + HOUR - 1);
    }

    /** 某小时的汇总在时序库里记的时刻。 */
    public static long stored(long hourStart) {
        long start = dayStart(dayOf(hourStart));
        return start + (hourStart - start) / HOUR * 1000;
    }

    /** {@link #stored} 的逆运算：由记的时刻得到真正的小时。 */
    public static long hourOf(long stored) {
        long start = dayStart(dayOf(stored));
        return start + (stored - start) / 1000 * HOUR;
    }
}
