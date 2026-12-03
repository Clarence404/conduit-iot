package dev.conduit.simulator;

/**
 * 「间歇在线」设备的作息：每 10 分钟一个周期，在线 8 分钟、离线 2 分钟。
 * 各设备的相位由设备 Key 的哈希决定，互相错开，不会同时掉线；纯函数，同一时刻同一设备结论固定。
 */
public final class IntermittentSchedule {

    /** 周期长度（毫秒）。 */
    public static final long CYCLE_MILLIS = 10 * 60_000L;
    /** 周期内在线时长（毫秒）。 */
    public static final long ONLINE_MILLIS = 8 * 60_000L;

    private IntermittentSchedule() {
    }

    /** 设备在周期内的相位偏移（毫秒，0 到周期之间），取自设备 Key 的哈希。 */
    public static long phaseOffset(String deviceKey) {
        long h = deviceKey.hashCode() * 0x9E3779B97F4A7C15L;
        h ^= h >>> 29;
        return Math.floorMod(h, CYCLE_MILLIS);
    }

    /** 设备在 nowMillis 这一刻是否应在线。 */
    public static boolean online(String deviceKey, long nowMillis) {
        return Math.floorMod(nowMillis + phaseOffset(deviceKey), CYCLE_MILLIS) < ONLINE_MILLIS;
    }
}
