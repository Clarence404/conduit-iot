package dev.conduit.collector.poll;

import java.util.Map;

/**
 * 一台设备最近的读取情况。
 *
 * @param online      当前算不算在线：连续 3 次读不到才算离线，读到一次即恢复
 * @param failures    连续失败次数
 * @param lastAt      最近一次读取的时刻
 * @param lastOkAt    最近一次读到数据的时刻，没有为 0
 * @param error       最近一次整台失败的原因，成功为 null
 * @param pointErrors 读不了的测点
 */
public record DeviceStatus(boolean online, int failures, long lastAt, long lastOkAt, ReadError error,
                           Map<String, ReadError> pointErrors) {

    static final DeviceStatus UNKNOWN = new DeviceStatus(false, 0, 0, 0, null, Map.of());
    /** 连续这么多次读不到才算离线。 */
    static final int OFFLINE_AFTER = 3;

    DeviceStatus next(DeviceReader.Result r, long now) {
        if (r.error() == null) {
            return new DeviceStatus(true, 0, now, now, null, r.pointErrors());
        }
        int count = failures + 1;
        return new DeviceStatus(online && count < OFFLINE_AFTER, count, now, lastOkAt, r.error(), r.pointErrors());
    }

    /** 除时间以外是否相同：不同才需要马上告诉平台。 */
    boolean sameAs(DeviceStatus o) {
        return online == o.online && error == o.error && pointErrors.equals(o.pointErrors) && (lastAt == 0) == (o.lastAt == 0);
    }
}
