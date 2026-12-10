package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.common.bus.BusSlots;
import dev.conduit.server.rules.runtime.ProcessorRegistry;
import dev.conduit.server.rules.runtime.SlotState;
import dev.conduit.server.rules.runtime.SlotStateCodec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 读取设备自检计数：按设备所在槽读 {@code rule_slot_state}、解码后取该设备的 {@code builtin.device-counter} 状态
 * （spec 12：计数只在存档里，不另建表）。因此数据新鲜度由存档决定，最多落后一个存档间隔，
 * {@link CounterView#updatedAt()} 给出存档时间。
 */
@Component
@ConditionalOnProperty(prefix = "conduit.rules.runtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DeviceCounterQuery {

    /**
     * 查询结果。
     *
     * @param counter   计数
     * @param updatedAt 该槽最近一次存档的时间
     */
    public record CounterView(Counter counter, Instant updatedAt) {
    }

    private final JdbcTemplate jdbc;
    private final ProcessorRegistry registry;

    public DeviceCounterQuery(JdbcTemplate jdbc, ProcessorRegistry registry) {
        this.jdbc = jdbc;
        this.registry = registry;
    }

    /**
     * 查设备计数；槽还没有存档、或该设备没有计数状态时为空。
     */
    public Optional<CounterView> find(String deviceKey) {
        int slot = BusSlots.slotOf(deviceKey);
        List<CounterView> rows = jdbc.query(
                "select state, updated_at from rule_slot_state where slot = ?", (rs, i) -> {
                    SlotState s = SlotStateCodec.decode(slot, rs.getBytes("state"), registry);
                    SlotState.Entry en = s.entry(deviceKey, DeviceCounterProcessor.ID, DeviceCounterProcessor.INSTANCE);
                    if (en == null) {
                        return null;
                    }
                    return new CounterView((Counter) en.state(), rs.getTimestamp("updated_at").toInstant());
                }, slot);
        return rows.stream().filter(java.util.Objects::nonNull).findFirst();
    }
}
