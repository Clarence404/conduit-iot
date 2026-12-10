package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.common.bus.BusSlots;
import dev.conduit.common.message.MessageType;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.InMemoryEffects;
import dev.conduit.server.rules.runtime.ProcessorRegistry;
import dev.conduit.server.rules.runtime.SlotState;
import dev.conduit.server.rules.runtime.SlotStateCodec;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 计数查询的集成测试：直接写一份槽存档，按设备读回计数与存档时间；没有存档 / 没有该设备时为空。 */
class DeviceCounterQueryIT extends IntegrationTestBase {

    ProcessorRegistry registry;
    DeviceCounterQuery query;

    @BeforeEach
    void setUp() {
        jdbc.update("delete from rule_slot_state");
        registry = new ProcessorRegistry(List.of(new DeviceCounterProcessor()));
        query = new DeviceCounterQuery(jdbc, registry);
    }

    @AfterEach
    void tearDown() {
        jdbc.update("delete from rule_slot_state");
    }

    @Test
    void queryReturnsCountsFromCheckpoint() {
        String dk = "dk-query-1";
        int slot = BusSlots.slotOf(dk);
        assertThat(query.find(dk)).isEmpty();

        DeviceCounterProcessor p = new DeviceCounterProcessor();
        SlotState state = new SlotState(slot);
        InMemoryEffects fx = new InMemoryEffects();
        Counter c = null;
        for (long ts : new long[]{1000, 2000, 2000, 3000}) {
            c = p.onMessage(new DeviceEvent("1-0", 1, "pk", dk, MessageType.PROPERTY, ts, ts,
                    Map.of("a", 1, "b", 2), false), "default", c, fx.create(state, dk, p.id()));
        }
        state.putEntry(dk, DeviceCounterProcessor.ID, "default", new SlotState.Entry(c, 0));
        state.appliedId("5-0");
        jdbc.update("insert into rule_slot_state (slot, epoch, applied_id, state, updated_at) values (?, 1, '5-0', ?, now())",
                slot, SlotStateCodec.encode(state, registry));

        DeviceCounterQuery.CounterView view = query.find(dk).orElseThrow();
        assertThat(view.counter().messages()).isEqualTo(4);
        assertThat(view.counter().rawProperties()).isEqualTo(8);
        assertThat(view.counter().dedupProperties()).isEqualTo(6);
        assertThat(view.counter().maxTs()).isEqualTo(3000);
        assertThat(view.updatedAt()).isNotNull();
        // 同槽的其他设备没有计数
        assertThat(query.find("dk-other-" + slot)).isEmpty();
    }
}
