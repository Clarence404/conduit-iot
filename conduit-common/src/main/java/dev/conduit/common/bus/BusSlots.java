package dev.conduit.common.bus;

/**
 * 设备到总线分区的映射：设备 → 1024 个固定槽 → S 条上行流。
 *
 * <p>槽号 = MurmurHash3 x86_32（seed 0，输入为 deviceKey 的 UTF-8 字节）按无符号数对 1024 取模。
 * 槽数固定写在代码里，不做配置项：它一旦变化，设备换槽、全部状态失效。
 * 槽到流取 {@code slot mod S}，S 须为 2 的幂：S 翻倍时每条旧流恰好分裂为两条（旧编号 i → i 或 i+S），
 * 因此扩容只需让一部分槽换流，不必整体重洗。
 * Python 同算法实现见 {@code docs/script/bus/bus_slot.py}，两者共用一组测试向量。
 */
public final class BusSlots {

    /** 槽数，固定值。 */
    public static final int SLOTS = 1024;

    private static final int C1 = 0xcc9e2d51;
    private static final int C2 = 0x1b873593;

    private BusSlots() {
    }

    /**
     * 标准 MurmurHash3 x86_32，尾部字节按小端处理。
     *
     * @param data 输入字节
     * @param seed 种子
     * @return 32 位哈希（有符号 int，按无符号数理解）
     */
    public static int murmur3(byte[] data, int seed) {
        int h = seed;
        int len = data.length;
        int blocks = len / 4;
        for (int i = 0; i < blocks; i++) {
            int o = i * 4;
            int k = (data[o] & 0xff) | (data[o + 1] & 0xff) << 8
                    | (data[o + 2] & 0xff) << 16 | (data[o + 3] & 0xff) << 24;
            k *= C1;
            k = Integer.rotateLeft(k, 15);
            k *= C2;
            h ^= k;
            h = Integer.rotateLeft(h, 13);
            h = h * 5 + 0xe6546b64;
        }
        int tail = blocks * 4;
        int rest = len & 3;
        if (rest > 0) {
            // 尾部 1～3 个字节按小端拼成一个整数后混入
            int k = 0;
            if (rest == 3) {
                k ^= (data[tail + 2] & 0xff) << 16;
            }
            if (rest >= 2) {
                k ^= (data[tail + 1] & 0xff) << 8;
            }
            k ^= data[tail] & 0xff;
            k *= C1;
            k = Integer.rotateLeft(k, 15);
            k *= C2;
            h ^= k;
        }
        h ^= len;
        h ^= h >>> 16;
        h *= 0x85ebca6b;
        h ^= h >>> 13;
        h *= 0xc2b2ae35;
        h ^= h >>> 16;
        return h;
    }

    /**
     * 设备所在的槽。
     *
     * @param deviceKey 设备 Key；null 归入槽 0（异常数据不应让流水线崩溃）
     * @return 0..1023
     */
    public static int slotOf(String deviceKey) {
        if (deviceKey == null) {
            return 0;
        }
        int h = murmur3(deviceKey.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0);
        return Integer.remainderUnsigned(h, SLOTS);
    }

    /**
     * 槽所在的流序号。
     *
     * @param slot    槽号
     * @param streams 流条数 S，须满足 {@link #validStreamCount}
     * @return 0..S-1
     */
    public static int streamOf(int slot, int streams) {
        return slot & (streams - 1);
    }

    /** S 是否合法：1..1024 之间的 2 的幂。 */
    public static boolean validStreamCount(int s) {
        return s >= 1 && s <= SLOTS && (s & (s - 1)) == 0;
    }
}
