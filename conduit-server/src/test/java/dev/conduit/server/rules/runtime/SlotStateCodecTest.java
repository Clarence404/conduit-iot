package dev.conduit.server.rules.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.conduit.common.message.MessageType;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** {@link SlotStateCodec} 单元测试。 */
class SlotStateCodecTest {

    private static DeviceEvent ev(String id, String dk, long ts) {
        return new DeviceEvent(id, 1L, "pk", dk, MessageType.PROPERTY, ts, ts, Map.of(), false);
    }

    private SlotState populated(TestProcessors.Recorder rec, ProcessorRegistry reg) {
        rec.timerDelay = 10;
        rec.version = 4;
        SlotEngine eng = new SlotEngine(reg, new InMemoryEffects());
        SlotState s = new SlotState(9);
        eng.apply(s, ev("5-0", "d1", 100));
        eng.apply(s, ev("6-0", "d2", 200));
        return s;
    }

    @Test
    void roundTrip() {
        var rec = new TestProcessors.Recorder("p", Set.of("r1", "r2"));
        var reg = TestProcessors.registry(rec);
        SlotState s = populated(rec, reg);
        SlotState back = SlotStateCodec.decode(9, SlotStateCodec.encode(s, reg), reg);
        assertThat(back.slot()).isEqualTo(9);
        assertThat(back.appliedId()).isEqualTo("6-0");
        assertThat(back.dirty()).isFalse();
        assertThat(back.maxTs("d1")).isEqualTo(100);
        assertThat(back.maxTs("d2")).isEqualTo(200);
        assertThat(back.maxTs("none")).isEqualTo(Long.MIN_VALUE);
        assertThat(back.entry("d1", "p", "r2").state()).isEqualTo("M");
        assertThat(back.entry("d1", "p", "r2").configVersion()).isEqualTo(4);
        assertThat(back.timers()).isEqualTo(s.timers()).hasSize(4);
        assertThat(back.droppedOnDecode()).isZero();
    }

    @Test
    void unknownProcessorEntriesDropped() {
        var rec = new TestProcessors.Recorder("p", Set.of("r1"));
        var other = new TestProcessors.Recorder("q", Set.of("r1"));
        var full = TestProcessors.registry(rec, other);
        SlotState s = populated(rec, full);
        new SlotEngine(full, new InMemoryEffects()).apply(s, ev("7-0", "d1", 300));
        SlotState back = SlotStateCodec.decode(9, SlotStateCodec.encode(s, full), TestProcessors.registry(rec));
        assertThat(back.entry("d1", "q", "r1")).isNull();
        assertThat(back.entry("d1", "p", "r1")).isNotNull();
        assertThat(back.droppedOnDecode()).isPositive();
        assertThat(back.timers()).allMatch(t -> t.processorId().equals("p"));
        assertThat(back.dirty()).isTrue();
    }

    @Test
    void unsupportedVersionThrows() {
        var reg = TestProcessors.registry(new TestProcessors.Recorder("p", Set.of("r1")));
        byte[] bytes = SlotStateCodec.encode(new SlotState(0), reg);
        bytes[0] = 2;
        assertThatThrownBy(() -> SlotStateCodec.decode(0, bytes, reg))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
