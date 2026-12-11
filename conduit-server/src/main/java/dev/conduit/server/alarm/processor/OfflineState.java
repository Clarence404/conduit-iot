package dev.conduit.server.alarm.processor;

import java.nio.ByteBuffer;

/**
 * 离线超时处理器的单个（设备，规则）状态（V0.5-B spec 3.3）。编码固定 26 字节，首字节为格式版本 1。
 *
 * @param tenantId     设备所属租户（定时器回调没有事件，按 spec 6.1 状态里另存）
 * @param ruleVersion  状态所依据的规则版本（定时器回调据此判断规则是否已变）
 * @param offlineSince 离线起点（下线事件 ts，毫秒），-1 表示在线（或尚未见过下线事件）
 * @param open         处理器认为告警开着（只是提示，开启与恢复以数据库为准）
 */
public record OfflineState(long tenantId, long ruleVersion, long offlineSince, boolean open) {

    /** 当前编码格式版本。 */
    static final byte FORMAT = 1;
    private static final int LENGTH = 1 + 8 * 3 + 1;

    /** 在线的初始状态。 */
    static OfflineState online(long tenantId, long ruleVersion) {
        return new OfflineState(tenantId, ruleVersion, -1, false);
    }

    /** 规则配置变化：保留离线起点与「告警开着」，只更新所依据的规则版本。 */
    OfflineState configChanged(long newVersion) {
        return new OfflineState(tenantId, newVersion, offlineSince, open);
    }

    /** 编码：版本、租户、规则版本、离线起点、开着标记。 */
    byte[] encode() {
        return ByteBuffer.allocate(LENGTH).put(FORMAT).putLong(tenantId).putLong(ruleVersion)
                .putLong(offlineSince).put((byte) (open ? 1 : 0)).array();
    }

    /**
     * 解码。
     *
     * @throws IllegalArgumentException 格式版本未知或长度不符
     */
    static OfflineState decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes[0] != FORMAT) {
            throw new IllegalArgumentException("未知的离线状态格式");
        }
        if (bytes.length != LENGTH) {
            throw new IllegalArgumentException("离线状态长度不符: " + bytes.length);
        }
        ByteBuffer b = ByteBuffer.wrap(bytes, 1, LENGTH - 1);
        return new OfflineState(b.getLong(), b.getLong(), b.getLong(), b.get() == 1);
    }
}
