package dev.conduit.server.command;

import java.security.SecureRandom;

/**
 * 指令 id 生成器：{@code "c-"} + ULID（26 位 Crockford Base32，前 10 位为毫秒时间戳，后 16 位为 80 位随机数）。
 * <p>单调：同一毫秒内（或系统时钟回拨时）沿用上一次的时间戳并把随机部分加 1，
 * 因此本进程内按生成顺序字典序严格递增；跨进程只保证按毫秒粗略有序。线程安全（同步方法）。
 * 不引入第三方 ULID 依赖。
 */
public final class CommandIds {

    /** id 前缀，与协议中的 {@code id} 一致。 */
    public static final String PREFIX = "c-";

    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private static long lastTime = -1;
    /** 80 位随机部分的高 16 位。 */
    private static long randHi;
    /** 80 位随机部分的低 64 位。 */
    private static long randLo;

    private CommandIds() {
    }

    /** 生成下一个指令 id，形如 {@code c-01JD3K…}（共 28 字符）。 */
    public static String next() {
        long time;
        long hi;
        long lo;
        synchronized (CommandIds.class) {
            long now = System.currentTimeMillis();
            if (now > lastTime) {
                lastTime = now;
                randHi = RANDOM.nextInt(1 << 16);
                randLo = RANDOM.nextLong();
            } else {
                // 同一毫秒或时钟回拨：随机部分加 1；80 位溢出（概率可忽略）时把时间戳推进 1 毫秒
                randLo++;
                if (randLo == 0) {
                    randHi = (randHi + 1) & 0xFFFF;
                    if (randHi == 0) {
                        lastTime++;
                    }
                }
            }
            time = lastTime;
            hi = randHi;
            lo = randLo;
        }
        return PREFIX + encode(time, hi, lo);
    }

    /**
     * 取出 id 中编码的毫秒时间戳（测试与排查用）。
     *
     * @throws IllegalArgumentException 不是本类生成的格式
     */
    static long timestampOf(String id) {
        if (id == null || id.length() != PREFIX.length() + 26 || !id.startsWith(PREFIX)) {
            throw new IllegalArgumentException("不是指令 id: " + id);
        }
        long time = 0;
        for (int i = 0; i < 10; i++) {
            int v = new String(ALPHABET).indexOf(id.charAt(PREFIX.length() + i));
            if (v < 0) {
                throw new IllegalArgumentException("不是指令 id: " + id);
            }
            time = (time << 5) | v;
        }
        return time;
    }

    /** 48 位时间戳编码为 10 字符，80 位随机数（hi 16 位 + lo 64 位）编码为 16 字符，均为大端。 */
    private static String encode(long time, long hi, long lo) {
        char[] out = new char[26];
        for (int i = 9; i >= 0; i--) {
            out[i] = ALPHABET[(int) (time & 31)];
            time >>>= 5;
        }
        for (int i = 25; i >= 10; i--) {
            out[i] = ALPHABET[(int) (lo & 31)];
            lo = (lo >>> 5) | (hi << 59);
            hi >>>= 5;
        }
        return new String(out);
    }
}
