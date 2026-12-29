package dev.conduit.collector.poll;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 全部设备最近的读取情况（V1.1-B），线程安全。 */
public final class StatusBoard {

    /** 一次读取带来的变化。 */
    public enum Change {
        NONE, WENT_ONLINE, WENT_OFFLINE
    }

    private final Map<String, DeviceStatus> statuses = new TreeMap<>();
    private boolean changed;

    /** 记下一次读取。 */
    public synchronized Change update(String deviceKey, DeviceReader.Result r, long now) {
        DeviceStatus before = statuses.get(deviceKey);
        if (before == null) {
            // 配置已换、旧的轮询线程迟到的结果
            return Change.NONE;
        }
        DeviceStatus after = before.next(r, now);
        statuses.put(deviceKey, after);
        changed |= !after.sameAs(before);
        return after.online() == before.online() ? Change.NONE : after.online() ? Change.WENT_ONLINE : Change.WENT_OFFLINE;
    }

    /** 换配置：不再采集的去掉，新加的从「还没读过」开始，其余保留。 */
    public synchronized void keepOnly(Collection<String> deviceKeys) {
        statuses.keySet().retainAll(deviceKeys);
        deviceKeys.forEach(k -> statuses.putIfAbsent(k, DeviceStatus.UNKNOWN));
        changed = true;
    }

    /** 当前读得到的设备。 */
    public synchronized List<String> online() {
        return statuses.entrySet().stream().filter(e -> e.getValue().online()).map(Map.Entry::getKey).toList();
    }

    public synchronized Map<String, DeviceStatus> snapshot() {
        return new TreeMap<>(statuses);
    }

    /** 上次报告之后有没有变化。 */
    public synchronized boolean changed() {
        return changed;
    }

    public synchronized void reported() {
        changed = false;
    }
}
