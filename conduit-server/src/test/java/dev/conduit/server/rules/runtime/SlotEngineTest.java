package dev.conduit.server.rules.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import dev.conduit.common.message.MessageType;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** {@link SlotEngine} 单元测试。 */
class SlotEngineTest {

    private final TestProcessors.Recorder rec = new TestProcessors.Recorder("p", Set.of("r1"));
    private final InMemoryEffects fx = new InMemoryEffects();
    private final SlotEngine engine = new SlotEngine(TestProcessors.registry(rec), fx);

    private static DeviceEvent ev(String id, String dk, long ts) {
        return new DeviceEvent(id, 1L, "pk", dk, MessageType.PROPERTY, ts, ts, Map.of(), false);
    }

    private static String stateOf(SlotState s, String dk) {
        return (String) s.entry(dk, "p", "r1").state();
    }

    @Test
    void outOfOrderMarkedPerDevice() {
        SlotState s = new SlotState(3);
        engine.apply(s, ev("1-0", "d1", 100));
        engine.apply(s, ev("2-0", "d1", 90));
        engine.apply(s, ev("3-0", "d2", 50));
        assertThat(stateOf(s, "d1")).isEqualTo("MO");
        assertThat(stateOf(s, "d2")).isEqualTo("M");
        assertThat(s.maxTs("d1")).isEqualTo(100);
    }

    @Test
    void configChangeCalledBeforeNextMessage() {
        SlotState s = new SlotState(0);
        engine.apply(s, ev("1-0", "d1", 1));
        rec.version = 5;
        engine.apply(s, ev("2-0", "d1", 2));
        assertThat(stateOf(s, "d1")).isEqualTo("MCM");
        assertThat(s.entry("d1", "p", "r1").configVersion()).isEqualTo(5);
        engine.apply(s, ev("3-0", "d1", 3));
        assertThat(stateOf(s, "d1")).isEqualTo("MCMM");
    }

    @Test
    void removedInstanceStateDropped() {
        rec.timerDelay = 10;
        SlotState s = new SlotState(0);
        engine.apply(s, ev("1-0", "d1", 1));
        assertThat(s.timers()).hasSize(1);
        rec.keys = Set.of("r2");
        engine.apply(s, ev("2-0", "d1", 2));
        assertThat(s.entry("d1", "p", "r1")).isNull();
        assertThat(s.entry("d1", "p", "r2")).isNotNull();
        assertThat(s.timers()).extracting(DeviceTimer::instanceKey).containsExactly("r2");
    }

    @Test
    void timerFiresOnceAtOrAfterFireAt() {
        rec.timerDelay = 10;
        SlotState s = new SlotState(0);
        engine.apply(s, ev("1-0", "d1", 100));
        assertThat(engine.fireDue(s, 109)).isZero();
        assertThat(engine.fireDue(s, 110)).isEqualTo(1);
        assertThat(engine.fireDue(s, 999)).isZero();
        assertThat(stateOf(s, "d1")).isEqualTo("MT");
        assertThat(fx.effectKeys()).contains("p/timer/d1/110");
    }

    @Test
    void timerRescheduleReplacesSameKey() {
        rec.timerDelay = 10;
        SlotState s = new SlotState(0);
        engine.apply(s, ev("1-0", "d1", 100));
        engine.apply(s, ev("2-0", "d1", 200));
        assertThat(s.timers()).extracting(DeviceTimer::fireAt).containsExactly(210L);
        assertThat(engine.fireDue(s, 1000)).isEqualTo(1);
    }

    @Test
    void replayProducesSameEffectKeys() {
        rec.timerDelay = 10;
        List<DeviceEvent> seq = List.of(ev("1-0", "d1", 100), ev("2-0", "d2", 105), ev("3-0", "d1", 90),
                ev("4-0", "d1", 120));
        InMemoryEffects fx2 = new InMemoryEffects();
        SlotEngine e2 = new SlotEngine(TestProcessors.registry(rec), fx2);
        SlotState a = new SlotState(1);
        SlotState b = new SlotState(1);
        seq.forEach(x -> engine.apply(a, x));
        engine.fireDue(a, 500);
        seq.forEach(x -> e2.apply(b, x));
        e2.fireDue(b, 500);
        assertThat(fx2.effectKeys()).isEqualTo(fx.effectKeys()).isNotEmpty();
        assertThat(SlotStateCodec.encode(a, TestProcessors.registry(rec)))
                .isEqualTo(SlotStateCodec.encode(b, TestProcessors.registry(rec)));
    }

    @Test
    void applyMarksDirtyAndSetsAppliedId() {
        SlotState s = new SlotState(0);
        assertThat(s.dirty()).isFalse();
        assertThat(s.appliedId()).isNull();
        engine.apply(s, ev("7-1", "d1", 1));
        assertThat(s.dirty()).isTrue();
        assertThat(s.appliedId()).isEqualTo("7-1");
        s.markClean();
        assertThat(s.dirty()).isFalse();
    }

    @Test
    void multiKeyReplayIndependentOfSetOrder() {
        var a = new TestProcessors.Recorder("p", new java.util.LinkedHashSet<>(List.of("r3", "r1", "r2")));
        var b = new TestProcessors.Recorder("p", new java.util.LinkedHashSet<>(List.of("r2", "r3", "r1")));
        a.timerDelay = 10;
        b.timerDelay = 10;
        InMemoryEffects fa = new InMemoryEffects();
        InMemoryEffects fb = new InMemoryEffects();
        var ra = TestProcessors.registry(a);
        var rb = TestProcessors.registry(b);
        SlotEngine ea = new SlotEngine(ra, fa);
        SlotEngine eb = new SlotEngine(rb, fb);
        SlotState sa = new SlotState(1);
        SlotState sb = new SlotState(1);
        for (DeviceEvent x : List.of(ev("1-0", "d2", 5), ev("2-0", "d1", 6), ev("3-0", "d2", 7))) {
            ea.apply(sa, x);
            eb.apply(sb, x);
        }
        ea.fireDue(sa, 1000);
        eb.fireDue(sb, 1000);
        assertThat(fa.effectKeys()).isEqualTo(fb.effectKeys()).hasSizeGreaterThan(6);
        assertThat(SlotStateCodec.encode(sa, ra)).isEqualTo(SlotStateCodec.encode(sb, rb));
    }

    /** 登记定时器后状态为 null：到期时该定时器被删除并计入孤儿数，不回调。 */
    @Test
    void timerOfNullStateIsRemovedAndCounted() {
        KeyedProcessor<String> p = new TestProcessors.Recorder("p", Set.of("r1")) {
            @Override
            public String onMessage(DeviceEvent e, String ik, String st, Effects fx) {
                fx.schedule(e.deviceKey(), ik, e.ts() + 10);
                return null;
            }
        };
        SlotEngine eng = new SlotEngine(TestProcessors.registry(p), fx);
        SlotState s = new SlotState(0);
        eng.apply(s, ev("1-0", "d1", 100));
        assertThat(s.timers()).hasSize(1);
        assertThat(eng.fireDue(s, 999)).isZero();
        assertThat(s.timers()).isEmpty();
        assertThat(eng.orphanTimers()).isEqualTo(1);
    }

    /** onTimer 以 fireAt = now 重新登记：一次 fireDue 只回调一次，定时器留到下一次。 */
    @Test
    void rescheduleAtOrBeforeNowDoesNotLoop() {
        int[] calls = {0};
        KeyedProcessor<String> p = new TestProcessors.Recorder("p", Set.of("r1")) {
            @Override
            public String onMessage(DeviceEvent e, String ik, String st, Effects fx) {
                fx.schedule(e.deviceKey(), ik, 500);
                return "M";
            }

            @Override
            public String onTimer(DeviceTimer t, String ik, String st, Effects fx) {
                calls[0]++;
                fx.schedule(t.deviceKey(), ik, 500);
                return st;
            }
        };
        SlotEngine eng = new SlotEngine(TestProcessors.registry(p), fx);
        SlotState s = new SlotState(0);
        eng.apply(s, ev("1-0", "d1", 100));
        assertThat(eng.fireDue(s, 500)).isEqualTo(1);
        assertThat(calls[0]).isEqualTo(1);
        assertThat(s.timers()).extracting(DeviceTimer::fireAt).containsExactly(500L);
        assertThat(eng.fireDue(s, 500)).isEqualTo(1);
        assertThat(calls[0]).isEqualTo(2);
    }
}
