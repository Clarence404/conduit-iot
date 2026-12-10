package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.rules.runtime.DeviceEvent;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;

/**
 * 内置自检处理器的设备计数状态（不可变）。
 *
 * <p>去重规则（spec 6.2）：属性消息的 {@code ts > maxTs} 直接计入；{@code ts <= maxTs} 且在 {@code recentTs}
 * 中视为重复（只计 {@code messages} 与 {@code rawProperties}），不在其中（乱序的新点，或已滑出窗口的旧点）仍计入。
 * {@code recentTs} 升序，只保留 {@code maxTs} 之前 10 分钟内、最多 4096 个，状态因此有界。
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

    /** 去重窗口：只记住 maxTs 之前这么久的 ts。 */
    static final long WINDOW_MS = 600_000L;
    /** recentTs 的数量上限。 */
    static final int MAX_RECENT = 4096;
    private static final int FORMAT = 1;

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

    /** 序列化（首字节为格式版本）。 */
    public byte[] encode() {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.writeByte(FORMAT);
            out.writeLong(messages);
            out.writeLong(rawProperties);
            out.writeLong(dedupProperties);
            out.writeLong(maxTs);
            out.writeLong(connects);
            out.writeLong(disconnects);
            out.writeInt(recentTs.length);
            for (long t : recentTs) {
                out.writeLong(t);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    /** 反序列化；不认识的格式版本抛 IllegalArgumentException。 */
    public static Counter decode(byte[] bytes) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int format = in.readByte();
            if (format != FORMAT) {
                throw new IllegalArgumentException("不支持的计数状态格式版本：" + format);
            }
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
