package dev.conduit.server.alarm.processor;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Objects;

/**
 * 按日累计处理器的单个（设备，规则）状态（V0.5-B spec 3.4），不可变。
 *
 * <p>编码格式 2：首字节为格式版本，其后 tenantId、ruleVersion、day、maxTs、finalizedThroughDay 为 zigzag 变长整数，
 * value 为 8 字节 double 位模式，一个标志字节（bit0 hasValue、bit1 open、bit2 partial），recentTs 写个数、首个值与相邻差值
 * （与自检计数器 {@code Counter} 同一写法），最后是 zigzag 变长整数 fingerprint。格式 1 与之相同但没有最后的 fingerprint，
 * 解码时取 0（未知）。
 *
 * @param tenantId            设备所属租户（定时器回调没有事件，按 spec 6.1 状态里另存）
 * @param ruleVersion         状态所依据的规则版本（定时器回调据此判断规则是否已变）
 * @param fingerprint         状态所依据的判定指纹（{@code AlarmRule#judgmentFingerprint}），0 为未知
 * @param day                 正在累计的一天（站点时区的 epochDay）
 * @param value               当日值：求和为已计入的值之和，设备当日累计为当天 ts 最大那条的值
 * @param hasValue            当天是否已有计入的数据（没有时 BELOW 也算低于）
 * @param maxTs               当天已计入的最大 ts，没有为 {@link Long#MIN_VALUE}
 * @param recentTs            仅求和：当天最近 2 分钟（数据时间）内、最多 4096 个已计入的 ts，升序，用于按 ts 去重
 * @param open                处理器认为告警开着（只是提示，开启与恢复以数据库为准）
 * @param finalizedThroughDay 已判定（结束）到哪一天（含），之后到达的这些天的数据记 {@code LATE_FOR_DAY}
 * @param partial             当天只观测了一部分（状态在当天新建，或当天改了规则）：该日结束时不判定「低于下限」
 */
public record DailyState(long tenantId, long ruleVersion, long fingerprint, long day, double value, boolean hasValue, long maxTs,
                         long[] recentTs, boolean open, long finalizedThroughDay, boolean partial) {

    /** 去重窗口：只记住当天 maxTs 之前这么久的 ts（数据时间），同自检计数器。 */
    static final long WINDOW_MS = 120_000L;
    /** recentTs 的数量上限，同自检计数器。 */
    static final int MAX_RECENT = 4096;
    /** 当前编码格式版本。 */
    static final byte FORMAT = 2;
    private static final byte FORMAT_1 = 1;
    private static final long[] NONE = new long[0];

    /** 从 {@code day} 开始累计的空状态（此前的日子视为已判定，不回溯）；这一天只观测了一部分，标 partial。 */
    static DailyState start(long tenantId, long ruleVersion, long fingerprint, long day, boolean open) {
        return new DailyState(tenantId, ruleVersion, fingerprint, day, 0, false, Long.MIN_VALUE, NONE, open, day - 1,
                true);
    }

    /** {@code day} 已判定之后进入下一天：清空累计，告警标记取判定结果；下一天从 0 点起完整观测。 */
    DailyState nextDay(boolean openAfter) {
        return new DailyState(tenantId, ruleVersion, fingerprint, day + 1, 0, false, Long.MIN_VALUE, NONE, openAfter,
                day, false);
    }

    /**
     * 规则配置变化。已是该版本时原样返回（定时器已先应用过同一变化，引擎在下一条消息前又报告一次）。
     * 判定指纹相同（只改了名称、级别、邮箱等）：只换版本，当天累计与 partial 照旧。指纹不同或未知：保留「告警开着」与
     * 已判定的日子，换成新版本与指纹，清空当天的累计（从下一条消息重新开始）并标 partial。
     */
    DailyState configChanged(long newVersion, long newFingerprint) {
        if (newVersion == ruleVersion) {
            return this;
        }
        if (fingerprint != 0 && fingerprint == newFingerprint) {
            return new DailyState(tenantId, newVersion, fingerprint, day, value, hasValue, maxTs, recentTs, open,
                    finalizedThroughDay, partial);
        }
        return new DailyState(tenantId, newVersion, newFingerprint, day, 0, false, Long.MIN_VALUE, NONE, open, finalizedThroughDay,
                true);
    }

    /** 返回只改了「告警开着」的副本。 */
    DailyState withOpen(boolean flag) {
        return new DailyState(tenantId, ruleVersion, fingerprint, day, value, hasValue, maxTs, recentTs, flag, finalizedThroughDay,
                partial);
    }

    /**
     * 求和：同一 ts 的重复只加一次（{@code ts ≤ maxTs} 且在 recentTs 中视为重复，规则同自检计数器）。
     *
     * @return 新状态；重复时只修剪窗口
     */
    DailyState addDistinct(long ts, double v) {
        boolean duplicate = ts <= maxTs && Arrays.binarySearch(recentTs, ts) >= 0;
        long newMax = Math.max(maxTs, ts);
        long[] recent = prune(duplicate ? recentTs : insert(recentTs, ts), newMax);
        return new DailyState(tenantId, ruleVersion, fingerprint, day, duplicate ? value : value + v, true, newMax, recent, open,
                finalizedThroughDay, partial);
    }

    /** 设备当日累计：只有 ts 大于当天已见最大 ts 的消息才改当日值（同 ts 的重复与更早的乱序消息不改）。 */
    DailyState latest(long ts, double v) {
        if (ts <= maxTs) {
            return this;
        }
        return new DailyState(tenantId, ruleVersion, fingerprint, day, v, true, ts, NONE, open, finalizedThroughDay,
                partial);
    }

    private static long[] insert(long[] sorted, long ts) {
        int pos = Arrays.binarySearch(sorted, ts);
        int at = pos >= 0 ? pos : -pos - 1;
        long[] out = new long[sorted.length + 1];
        System.arraycopy(sorted, 0, out, 0, at);
        out[at] = ts;
        System.arraycopy(sorted, at, out, at + 1, sorted.length - at);
        return out;
    }

    /** 去掉早于 maxTs − 窗口的，超过上限时只留最新的 MAX_RECENT 个。 */
    private static long[] prune(long[] sorted, long maxTs) {
        long floor = maxTs - WINDOW_MS;
        int from = 0;
        while (from < sorted.length && sorted[from] < floor) {
            from++;
        }
        from = Math.max(from, sorted.length - MAX_RECENT);
        return from == 0 ? sorted : Arrays.copyOfRange(sorted, from, sorted.length);
    }

    /** 编码（格式见类注释）。 */
    byte[] encode() {
        ByteArrayOutputStream out = new ByteArrayOutputStream(48 + recentTs.length * 2);
        out.write(FORMAT);
        for (long v : new long[]{tenantId, ruleVersion, day, maxTs, finalizedThroughDay}) {
            writeVarLong(out, zigzag(v));
        }
        long bits = Double.doubleToRawLongBits(value);
        for (int i = 7; i >= 0; i--) {
            out.write((int) (bits >>> (i * 8)));
        }
        out.write((hasValue ? 1 : 0) | (open ? 2 : 0) | (partial ? 4 : 0));
        writeVarLong(out, recentTs.length);
        for (int i = 0; i < recentTs.length; i++) {
            writeVarLong(out, i == 0 ? zigzag(recentTs[0]) : recentTs[i] - recentTs[i - 1]);
        }
        writeVarLong(out, zigzag(fingerprint));
        return out.toByteArray();
    }

    /**
     * 解码格式 2 与格式 1。
     *
     * @throws IllegalArgumentException 格式版本未知、数据截断或多余
     */
    static DailyState decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || (bytes[0] != FORMAT && bytes[0] != FORMAT_1)) {
            throw new IllegalArgumentException("未知的按日累计状态格式");
        }
        int[] pos = {1};
        long[] head = new long[5];
        for (int i = 0; i < head.length; i++) {
            head[i] = unzigzag(readVarLong(bytes, pos));
        }
        if (pos[0] + 9 > bytes.length) {
            throw new IllegalArgumentException("按日累计状态数据截断");
        }
        long bits = 0;
        for (int i = 0; i < 8; i++) {
            bits = (bits << 8) | (bytes[pos[0]++] & 0xFF);
        }
        int flags = bytes[pos[0]++];
        long n = readVarLong(bytes, pos);
        if (n < 0 || n > MAX_RECENT) {
            throw new IllegalArgumentException("按日累计状态 recentTs 个数非法：" + n);
        }
        long[] recent = new long[(int) n];
        for (int i = 0; i < recent.length; i++) {
            long v = readVarLong(bytes, pos);
            recent[i] = i == 0 ? unzigzag(v) : recent[i - 1] + v;
        }
        long fingerprint = bytes[0] == FORMAT ? unzigzag(readVarLong(bytes, pos)) : 0;
        if (pos[0] != bytes.length) {
            throw new IllegalArgumentException("按日累计状态长度不符: " + bytes.length);
        }
        return new DailyState(head[0], head[1], fingerprint, head[2], Double.longBitsToDouble(bits), (flags & 1) != 0, head[3],
                recent, (flags & 2) != 0, head[4], (flags & 4) != 0);
    }

    private static long zigzag(long v) {
        return (v << 1) ^ (v >> 63);
    }

    private static long unzigzag(long v) {
        return (v >>> 1) ^ -(v & 1);
    }

    /** 按无符号 7 位一组写出（最多 10 字节）。 */
    private static void writeVarLong(ByteArrayOutputStream out, long v) {
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static long readVarLong(byte[] b, int[] pos) {
        long v = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (pos[0] >= b.length) {
                throw new IllegalArgumentException("按日累计状态数据截断");
            }
            int x = b[pos[0]++] & 0xFF;
            v |= (long) (x & 0x7F) << shift;
            if ((x & 0x80) == 0) {
                return v;
            }
        }
        throw new IllegalArgumentException("按日累计状态变长整数过长");
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof DailyState s && tenantId == s.tenantId && ruleVersion == s.ruleVersion
                && fingerprint == s.fingerprint && day == s.day
                && Double.compare(value, s.value) == 0 && hasValue == s.hasValue && maxTs == s.maxTs
                && Arrays.equals(recentTs, s.recentTs) && open == s.open
                && finalizedThroughDay == s.finalizedThroughDay && partial == s.partial;
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(tenantId, ruleVersion, fingerprint, day, value, hasValue, maxTs, open, finalizedThroughDay, partial)
                + Arrays.hashCode(recentTs);
    }

    @Override
    public String toString() {
        return "DailyState[tenantId=" + tenantId + ", ruleVersion=" + ruleVersion + ", fingerprint=" + fingerprint
                + ", day=" + day + ", value="
                + value + ", hasValue=" + hasValue + ", maxTs=" + maxTs + ", recent=" + recentTs.length + ", open="
                + open + ", finalizedThroughDay=" + finalizedThroughDay + ", partial=" + partial + "]";
    }
}
