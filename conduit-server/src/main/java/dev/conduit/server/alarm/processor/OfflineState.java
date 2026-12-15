package dev.conduit.server.alarm.processor;

import java.nio.ByteBuffer;

/**
 * 离线超时处理器的单个（设备，规则）状态（V0.5-B spec 3.3）。编码首字节为格式版本：当前为 2（34 字节），
 * 仍能读格式 1（26 字节，没有 {@code lastPresenceTs}，按离线起点补齐）。
 *
 * @param tenantId       设备所属租户（定时器回调没有事件，按 spec 6.1 状态里另存）
 * @param ruleVersion    状态所依据的规则版本（定时器回调据此判断规则是否已变）
 * @param offlineSince   离线起点（下线事件 ts，EMQX 时钟毫秒），-1 表示在线（或尚未见过下线事件）
 * @param lastPresenceTs 已处理的最新一条上下线事件的 ts（EMQX 时钟），没有为 {@link Long#MIN_VALUE}；
 *                       上下线事件只与上下线事件比较先后，不与设备时间（属性）或平台接收时间比较
 * @param open           处理器认为告警开着（只是提示，开启与恢复以数据库为准）
 */
public record OfflineState(long tenantId, long ruleVersion, long offlineSince, long lastPresenceTs, boolean open) {

    /** 当前编码格式版本。 */
    static final byte FORMAT = 2;
    private static final byte FORMAT_1 = 1;
    private static final int LENGTH = 1 + 8 * 4 + 1;
    private static final int LENGTH_1 = 1 + 8 * 3 + 1;

    /** 在线的初始状态。 */
    static OfflineState online(long tenantId, long ruleVersion) {
        return new OfflineState(tenantId, ruleVersion, -1, Long.MIN_VALUE, false);
    }

    /** 规则配置变化：保留离线起点、最新上下线事件时间与「告警开着」，只更新所依据的规则版本。 */
    OfflineState configChanged(long newVersion) {
        return new OfflineState(tenantId, newVersion, offlineSince, lastPresenceTs, open);
    }

    /** 记下已处理的最新上下线事件时间。 */
    OfflineState withPresence(long ts) {
        return new OfflineState(tenantId, ruleVersion, offlineSince, Math.max(lastPresenceTs, ts), open);
    }

    /** 编码（格式 2）：版本、租户、规则版本、离线起点、最新上下线事件时间、开着标记。 */
    byte[] encode() {
        return ByteBuffer.allocate(LENGTH).put(FORMAT).putLong(tenantId).putLong(ruleVersion)
                .putLong(offlineSince).putLong(lastPresenceTs).put((byte) (open ? 1 : 0)).array();
    }

    /**
     * 解码格式 2 与格式 1（格式 1 的最新上下线事件时间取离线起点；在线时取 {@link Long#MIN_VALUE}，即不限制）。
     *
     * @throws IllegalArgumentException 格式版本未知或长度不符
     */
    static OfflineState decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || (bytes[0] != FORMAT && bytes[0] != FORMAT_1)) {
            throw new IllegalArgumentException("未知的离线状态格式");
        }
        int expected = bytes[0] == FORMAT ? LENGTH : LENGTH_1;
        if (bytes.length != expected) {
            throw new IllegalArgumentException("离线状态长度不符: " + bytes.length);
        }
        ByteBuffer b = ByteBuffer.wrap(bytes, 1, expected - 1);
        long tenantId = b.getLong();
        long ruleVersion = b.getLong();
        long offlineSince = b.getLong();
        long lastPresence = bytes[0] == FORMAT ? b.getLong() : (offlineSince >= 0 ? offlineSince : Long.MIN_VALUE);
        return new OfflineState(tenantId, ruleVersion, offlineSince, lastPresence, b.get() == 1);
    }
}
