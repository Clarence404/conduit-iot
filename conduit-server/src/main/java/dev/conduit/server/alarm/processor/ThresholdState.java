package dev.conduit.server.alarm.processor;

import java.nio.ByteBuffer;

/**
 * 阈值持续处理器的单个（设备，规则）状态（V0.5-B spec 3.2）。编码固定 34 字节，首字节为格式版本 1。
 *
 * @param tenantId         设备所属租户（定时器回调没有事件，按 spec 6.1 状态里另存）
 * @param ruleVersion      状态所依据的规则版本
 * @param satisfiedSince   「满足中」的起点（数据时间毫秒），-1 表示不在满足中
 * @param unsatisfiedSince 告警开着时「不满足」的起点，-1 表示没有
 * @param open             处理器认为告警开着（只是提示，开启与恢复以数据库为准）
 */
public record ThresholdState(long tenantId, long ruleVersion, long satisfiedSince, long unsatisfiedSince,
                             boolean open) {

    /** 当前编码格式版本。 */
    static final byte FORMAT = 1;
    /** 版本 1 的编码长度。 */
    private static final int LENGTH = 1 + 8 * 4 + 1;

    /** 规则首次适用于该设备时的初始状态。 */
    static ThresholdState initial(long tenantId, long ruleVersion) {
        return new ThresholdState(tenantId, ruleVersion, -1, -1, false);
    }

    /** 规则配置变化：保留「告警开着」，清空两个起点，按新参数从头计时。 */
    ThresholdState configChanged(long newVersion) {
        return new ThresholdState(tenantId, newVersion, -1, -1, open);
    }

    /** 编码：版本、租户、规则版本、两个起点、开着标记。 */
    byte[] encode() {
        return ByteBuffer.allocate(LENGTH).put(FORMAT).putLong(tenantId).putLong(ruleVersion)
                .putLong(satisfiedSince).putLong(unsatisfiedSince).put((byte) (open ? 1 : 0)).array();
    }

    /**
     * 解码。
     *
     * @throws IllegalArgumentException 格式版本未知或长度不符
     */
    static ThresholdState decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes[0] != FORMAT) {
            throw new IllegalArgumentException("未知的阈值状态格式");
        }
        if (bytes.length != LENGTH) {
            throw new IllegalArgumentException("阈值状态长度不符: " + bytes.length);
        }
        ByteBuffer b = ByteBuffer.wrap(bytes, 1, LENGTH - 1);
        return new ThresholdState(b.getLong(), b.getLong(), b.getLong(), b.getLong(), b.get() == 1);
    }
}
