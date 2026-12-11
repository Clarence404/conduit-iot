package dev.conduit.server.rules.runtime;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;

/**
 * 一个槽（slot = BusSlots.slotOf(deviceKey)）的全部规则运行时状态：
 * 按（设备，处理器，实例键）的状态与其配置版本、每台设备已处理的最大 ts、定时器有序集合、
 * 以及本槽已应用到的总线位置。纯内存、非线程安全，由持有者的单线程串行访问。
 */
public final class SlotState {

    /** （处理器，实例键）。 */
    public record InstanceKey(String processorId, String instanceKey) {
    }

    /** 单个实例的状态及其写入时的配置版本。 */
    public static final class Entry {
        private final Object state;
        private final long configVersion;

        public Entry(Object state, long configVersion) {
            this.state = state;
            this.configVersion = configVersion;
        }

        public Object state() {
            return state;
        }

        public long configVersion() {
            return configVersion;
        }
    }

    /** 单台设备的状态。 */
    static final class DeviceData {
        long maxTs = Long.MIN_VALUE;
        final Map<InstanceKey, Entry> entries = new LinkedHashMap<>();
    }

    private record TimerId(String deviceKey, String processorId, String instanceKey) {
    }

    private static final Comparator<DeviceTimer> TIMER_ORDER = Comparator
            .comparingLong(DeviceTimer::fireAt)
            .thenComparing(DeviceTimer::deviceKey)
            .thenComparing(DeviceTimer::processorId)
            .thenComparing(DeviceTimer::instanceKey);

    private final int slot;
    private final Map<String, DeviceData> devices = new LinkedHashMap<>();
    private final TreeSet<DeviceTimer> timers = new TreeSet<>(TIMER_ORDER);
    private final Map<TimerId, DeviceTimer> timerIndex = new HashMap<>();
    private String appliedId;
    private boolean dirty;
    private int droppedOnDecode;
    private int encodedSize;

    public SlotState(int slot) {
        this.slot = slot;
    }

    public int slot() {
        return slot;
    }

    /** 本槽已应用到的总线条目 id；由 {@link SlotEngine#apply} 随事件更新，未应用过为 null。 */
    public String appliedId() {
        return appliedId;
    }

    public void appliedId(String id) {
        this.appliedId = id;
    }

    /** 自上次存档（{@link #markClean}）以来是否有变化。 */
    public boolean dirty() {
        return dirty;
    }

    public void markDirty() {
        dirty = true;
    }

    /** 存档成功后由持有者调用。 */
    public void markClean() {
        dirty = false;
    }

    /** 最近一次存档编码（或从存档加载）的字节数，供状态规模指标使用；从未编码为 0。 */
    public int encodedSize() {
        return encodedSize;
    }

    void encodedSize(int bytes) {
        this.encodedSize = bytes;
    }

    /** 是否没有任何设备状态与定时器（空槽）。 */
    public boolean isEmpty() {
        return devices.isEmpty() && timers.isEmpty();
    }

    /** 解码时因处理器 id 未知而丢弃的条目（状态与定时器）数。 */
    public int droppedOnDecode() {
        return droppedOnDecode;
    }

    void droppedOnDecode(int n) {
        this.droppedOnDecode = n;
    }

    /** 该设备已处理的最大 ts；没有记录返回 Long.MIN_VALUE。 */
    public long maxTs(String deviceKey) {
        DeviceData d = devices.get(deviceKey);
        return d == null ? Long.MIN_VALUE : d.maxTs;
    }

    public void maxTs(String deviceKey, long ts) {
        device(deviceKey).maxTs = ts;
    }

    /** 取实例状态条目，不存在返回 null。 */
    public Entry entry(String deviceKey, String processorId, String instanceKey) {
        DeviceData d = devices.get(deviceKey);
        return d == null ? null : d.entries.get(new InstanceKey(processorId, instanceKey));
    }

    public void putEntry(String deviceKey, String processorId, String instanceKey, Entry e) {
        device(deviceKey).entries.put(new InstanceKey(processorId, instanceKey), e);
    }

    public void removeEntry(String deviceKey, String processorId, String instanceKey) {
        DeviceData d = devices.get(deviceKey);
        if (d != null) {
            d.entries.remove(new InstanceKey(processorId, instanceKey));
        }
    }

    /** 该设备下某处理器当前持有状态的全部实例键（快照）。 */
    public java.util.List<String> instanceKeysOf(String deviceKey, String processorId) {
        DeviceData d = devices.get(deviceKey);
        if (d == null) {
            return java.util.List.of();
        }
        return d.entries.keySet().stream()
                .filter(k -> k.processorId().equals(processorId))
                .map(InstanceKey::instanceKey).toList();
    }

    /** 全部设备数据，供编码使用。 */
    Map<String, DeviceData> devices() {
        return devices;
    }

    DeviceData device(String deviceKey) {
        return devices.computeIfAbsent(deviceKey, k -> new DeviceData());
    }

    /** 登记定时器；同（设备，处理器，实例键）的旧定时器被替换。 */
    public void scheduleTimer(DeviceTimer t) {
        DeviceTimer old = timerIndex.put(new TimerId(t.deviceKey(), t.processorId(), t.instanceKey()), t);
        if (old != null) {
            timers.remove(old);
        }
        timers.add(t);
    }

    public void cancelTimer(String deviceKey, String processorId, String instanceKey) {
        DeviceTimer old = timerIndex.remove(new TimerId(deviceKey, processorId, instanceKey));
        if (old != null) {
            timers.remove(old);
        }
    }

    /** 该（设备，处理器，实例）是否已登记定时器。 */
    boolean hasTimer(String deviceKey, String processorId, String instanceKey) {
        return timerIndex.containsKey(new TimerId(deviceKey, processorId, instanceKey));
    }

    /** 取出并移除 fireAt ≤ now 的最早定时器，没有返回 null。 */
    DeviceTimer pollDue(long now) {
        if (timers.isEmpty() || timers.first().fireAt() > now) {
            return null;
        }
        DeviceTimer t = timers.pollFirst();
        timerIndex.remove(new TimerId(t.deviceKey(), t.processorId(), t.instanceKey()));
        return t;
    }

    /** 按 fireAt 升序的定时器快照。 */
    public java.util.List<DeviceTimer> timers() {
        return java.util.List.copyOf(timers);
    }
}
