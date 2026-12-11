package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.rules.runtime.DeviceEvent;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;

/**
 * 内置自检处理器的设备计数状态（不可变）。
 *
 * <p>去重规则（spec 6.2）：属性消息的 {@code ts > maxTs} 直接计入；{@code ts <= maxTs} 且在 {@code recentTs}
 * 中视为重复（只计 {@code messages} 与 {@code rawProperties}），不在其中（乱序的新点，或已滑出窗口的旧点）仍计入。
 * {@code recentTs} 升序，只保留 {@code maxTs} 之前 2 分钟（数据时间）内、最多 4096 个，状态因此有界。
 * 窗口取 2 分钟而非更长：总线上的重复来自 EMQX 重投与可靠上报重发，都在秒级到几十秒内到达；
 * 设备离线期间 maxTs 不前进，窗口随之冻结。窗口越长，每秒上报的设备存档越大（每次存档整槽重写）。
 *
 * <p>编码格式 2（2026-12-11）：各计数与 maxTs 为 zigzag 变长整数，recentTs 写个数、首个值与相邻差值（变长整数）；
 * 仍能读出格式 1（逐个 8 字节写出）的旧存档。
 *
 * @param messages        已处理的属性消息数（含重复）
 * @param rawProperties   收到的测点总数（含重复）
 * @param dedupProperties 去重后计入的测点总数
 * @param maxTs           已见最大 ts，没有为 {@link Long#MIN_VALUE}
 * @param connects        上线事件数
 * @param disconnects     下线事件数
 * @param recentTs        最近窗口内已计入的 ts，升序
 */
public record Counter(long messages, long rawProperties, long dedupProperties, long maxTs,
                      long connects, long disconnects, long[] recentTs) {

    /** 去重窗口：只记住 maxTs 之前这么久的 ts（数据时间）。 */
    static final long WINDOW_MS = 120_000L;
    /** recentTs 的数量上限。 */
    static final int MAX_RECENT = 4096;
    private static final int LEGACY_FORMAT = 1;
    private static final int FORMAT = 2;

    /** 全零的初始状态。 */
    public static Counter empty() {
        return new Counter(0, 0, 0, Long.MIN_VALUE, 0, 0, new long[0]);
    }

    /**
     * 应用一条事件，返回新状态；属性消息按上述规则去重，上下线事件分别计数，其他类型原样返回。
     */
    public Counter apply(DeviceEvent e) {
        MessageType type = e.type();
        if (type == MessageType.PRESENCE_CONNECTED) {
            return new Counter(messages, rawProperties, dedupProperties, maxTs, connects + 1, disconnects, recentTs);
        }
        if (type == MessageType.PRESENCE_DISCONNECTED) {
            return new Counter(messages, rawProperties, dedupProperties, maxTs, connects, disconnects + 1, recentTs);
        }
        if (type != MessageType.PROPERTY) {
            return this;
        }
        long ts = e.ts();
        int props = e.properties() == null ? 0 : e.properties().size();
        boolean duplicate = ts <= maxTs && Arrays.binarySearch(recentTs, ts) >= 0;
        long newMax = Math.max(maxTs, ts);
        long[] recent = recentTs;
        if (!duplicate) {
            recent = insert(recentTs, ts);
            recent = prune(recent, newMax);
        } else {
            recent = prune(recent, newMax);
        }
        return new Counter(messages + 1, rawProperties + props, dedupProperties + (duplicate ? 0 : props), newMax,
                connects, disconnects, recent);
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

    /** 去掉早于 maxTs - 窗口的，并在超过上限时只留最新的 MAX_RECENT 个。 */
    private static long[] prune(long[] sorted, long maxTs) {
        long floor = maxTs - WINDOW_MS;
        int from = 0;
        while (from < sorted.length && sorted[from] < floor) {
            from++;
        }
        from = Math.max(from, sorted.length - MAX_RECENT);
        return from == 0 ? sorted : Arrays.copyOfRange(sorted, from, sorted.length);
    }

    /** 序列化（首字节为格式版本 2，其余为变长整数，见类注释）。 */
    public byte[] encode() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(32 + recentTs.length * 2);
        bos.write(FORMAT);
        for (long v : new long[]{messages, rawProperties, dedupProperties, maxTs, connects, disconnects}) {
            writeVarLong(bos, zigzag(v));
        }
        writeVarLong(bos, recentTs.length);
        long prev = 0;
        for (int i = 0; i < recentTs.length; i++) {
            // 首个写绝对值（zigzag），其后写与前一个的差（升序，非负）
            writeVarLong(bos, i == 0 ? zigzag(recentTs[0]) : recentTs[i] - prev);
            prev = recentTs[i];
        }
        return bos.toByteArray();
    }

    /** 反序列化格式 2 或旧格式 1；不认识的格式版本或数据截断抛 IllegalArgumentException。 */
    public static Counter decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("计数状态为空");
        }
        if (bytes[0] == LEGACY_FORMAT) {
            return decodeLegacy(bytes);
        }
        if (bytes[0] != FORMAT) {
            throw new IllegalArgumentException("不支持的计数状态格式版本：" + bytes[0]);
        }
        int[] pos = {1};
        long[] head = new long[6];
        for (int i = 0; i < head.length; i++) {
            head[i] = unzigzag(readVarLong(bytes, pos));
        }
        long n = readVarLong(bytes, pos);
        if (n < 0 || n > MAX_RECENT) {
            throw new IllegalArgumentException("计数状态 recentTs 个数非法：" + n);
        }
        long[] recent = new long[(int) n];
        for (int i = 0; i < recent.length; i++) {
            long v = readVarLong(bytes, pos);
            recent[i] = i == 0 ? unzigzag(v) : recent[i - 1] + v;
        }
        return new Counter(head[0], head[1], head[2], head[3], head[4], head[5], recent);
    }

    private static Counter decodeLegacy(byte[] bytes) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            in.readByte();
            long messages = in.readLong();
            long raw = in.readLong();
            long dedup = in.readLong();
            long maxTs = in.readLong();
            long connects = in.readLong();
            long disconnects = in.readLong();
            long[] recent = new long[in.readInt()];
            for (int i = 0; i < recent.length; i++) {
                recent[i] = in.readLong();
            }
            return new Counter(messages, raw, dedup, maxTs, connects, disconnects, recent);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
                throw new IllegalArgumentException("计数状态数据截断");
            }
            int x = b[pos[0]++] & 0xFF;
            v |= (long) (x & 0x7F) << shift;
            if ((x & 0x80) == 0) {
                return v;
            }
        }
        throw new IllegalArgumentException("计数状态变长整数过长");
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Counter c && messages == c.messages && rawProperties == c.rawProperties
                && dedupProperties == c.dedupProperties && maxTs == c.maxTs && connects == c.connects
                && disconnects == c.disconnects && Arrays.equals(recentTs, c.recentTs);
    }

    @Override
    public int hashCode() {
        return 31 * java.util.Objects.hash(messages, rawProperties, dedupProperties, maxTs, connects, disconnects)
                + Arrays.hashCode(recentTs);
    }

    @Override
    public String toString() {
        return "Counter[messages=" + messages + ", rawProperties=" + rawProperties + ", dedupProperties="
                + dedupProperties + ", maxTs=" + maxTs + ", connects=" + connects + ", disconnects=" + disconnects
                + ", recent=" + recentTs.length + "]";
    }
}
