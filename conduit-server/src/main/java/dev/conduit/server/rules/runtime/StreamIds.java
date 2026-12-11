package dev.conduit.server.rules.runtime;

/**
 * Redis 流条目 id（{@code 毫秒-序号}）的比较与取毫秒。规则运行时按 id 判断槽的已应用位置、截断与积压。
 */
final class StreamIds {

    /** 流的起点：读 {@code XREAD … 0-0} 从第一条开始。 */
    static final String ZERO = "0-0";

    private StreamIds() {
    }

    /**
     * 比较两个条目 id；null 或空串视为 {@code 0-0}（最小），序号缺省为 0。
     *
     * @return 负数 / 0 / 正数 分别表示 a 小于 / 等于 / 大于 b
     */
    static int compare(String a, String b) {
        long[] x = parse(a);
        long[] y = parse(b);
        int c = Long.compareUnsigned(x[0], y[0]);
        return c != 0 ? c : Long.compareUnsigned(x[1], y[1]);
    }

    /** 两者中较小的一个（null 视为 {@code 0-0}）。 */
    static String min(String a, String b) {
        return compare(a, b) <= 0 ? a : b;
    }

    /** 条目 id 的毫秒部分；null 或空串为 0。 */
    static long millis(String id) {
        return parse(id)[0];
    }

    private static long[] parse(String id) {
        if (id == null || id.isEmpty()) {
            return new long[]{0, 0};
        }
        int dash = id.indexOf('-');
        if (dash < 0) {
            return new long[]{Long.parseUnsignedLong(id), 0};
        }
        return new long[]{Long.parseUnsignedLong(id.substring(0, dash)),
                Long.parseUnsignedLong(id.substring(dash + 1))};
    }
}
