package dev.conduit.server.alarm.processor;

import java.nio.ByteBuffer;

/**
 * 阈值持续处理器的单个（设备，规则）状态（V0.5-B spec 3.2）。编码首字节为格式版本：当前为 2（50 字节），
 * 仍能读格式 1（34 字节，没有判定指纹与属性数据最大 ts，分别取 0「未知」与 {@link Long#MIN_VALUE}「不限制」）。
 *
 * @param tenantId         设备所属租户（定时器回调没有事件，按 spec 6.1 状态里另存）
 * @param ruleVersion      状态所依据的规则版本
 * @param fingerprint      状态所依据的判定指纹（{@code AlarmRule#judgmentFingerprint}），0 为未知
 * @param satisfiedSince   「满足中」的起点（数据时间毫秒），-1 表示不在满足中
 * @param unsatisfiedSince 告警开着时「不满足」的起点，-1 表示没有
 * @param lastTs           本规则已判定过的带该属性的属性消息的最大 ts（设备时钟），没有为 {@link Long#MIN_VALUE}；
 *                         属性数据只与属性数据比较先后，不受上下线事件（EMQX 时钟）等其他时钟影响
 * @param open             处理器认为告警开着（只是提示，开启与恢复以数据库为准）
 */
public record ThresholdState(long tenantId, long ruleVersion, long fingerprint, long satisfiedSince,
                             long unsatisfiedSince, long lastTs, boolean open) {

    /** 当前编码格式版本。 */
    static final byte FORMAT = 2;
    private static final byte FORMAT_1 = 1;
    private static final int LENGTH = 1 + 8 * 6 + 1;
    private static final int LENGTH_1 = 1 + 8 * 4 + 1;

    /** 规则首次适用于该设备时的初始状态。 */
    static ThresholdState initial(long tenantId, long ruleVersion, long fingerprint) {
        return new ThresholdState(tenantId, ruleVersion, fingerprint, -1, -1, Long.MIN_VALUE, false);
    }

    /**
     * 规则配置变化。判定指纹相同（只改了名称、级别、邮箱等）：只更新版本，起点照旧；指纹不同或未知：保留「告警开着」
     * 与属性数据最大 ts，清空两个起点，按新参数从头计时。
     */
    ThresholdState configChanged(long newVersion, long newFingerprint) {
        if (fingerprint != 0 && fingerprint == newFingerprint) {
            return new ThresholdState(tenantId, newVersion, fingerprint, satisfiedSince, unsatisfiedSince, lastTs,
                    open);
        }
        return new ThresholdState(tenantId, newVersion, newFingerprint, -1, -1, lastTs, open);
    }

    /** 返回换了两个起点、开着标记并记下本条 ts 的副本。 */
    ThresholdState next(long satisfied, long unsatisfied, long ts, boolean openAfter) {
        return new ThresholdState(tenantId, ruleVersion, fingerprint, satisfied, unsatisfied, Math.max(lastTs, ts),
                openAfter);
    }

    /** 编码（格式 2）：版本、租户、规则版本、指纹、两个起点、属性数据最大 ts、开着标记。 */
    byte[] encode() {
        return ByteBuffer.allocate(LENGTH).put(FORMAT).putLong(tenantId).putLong(ruleVersion).putLong(fingerprint)
                .putLong(satisfiedSince).putLong(unsatisfiedSince).putLong(lastTs).put((byte) (open ? 1 : 0))
                .array();
    }

    /**
     * 解码格式 2 与格式 1。
     *
     * @throws IllegalArgumentException 格式版本未知或长度不符
     */
    static ThresholdState decode(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || (bytes[0] != FORMAT && bytes[0] != FORMAT_1)) {
            throw new IllegalArgumentException("未知的阈值状态格式");
        }
        int expected = bytes[0] == FORMAT ? LENGTH : LENGTH_1;
        if (bytes.length != expected) {
            throw new IllegalArgumentException("阈值状态长度不符: " + bytes.length);
        }
        ByteBuffer b = ByteBuffer.wrap(bytes, 1, expected - 1);
        if (bytes[0] == FORMAT_1) {
            return new ThresholdState(b.getLong(), b.getLong(), 0, b.getLong(), b.getLong(), Long.MIN_VALUE,
                    b.get() == 1);
        }
        return new ThresholdState(b.getLong(), b.getLong(), b.getLong(), b.getLong(), b.getLong(), b.getLong(),
                b.get() == 1);
    }
}
