package dev.conduit.server.rules.runtime.builtin;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.InMemoryEffects;
import dev.conduit.server.rules.runtime.SlotState;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 计数处理器的单元测试：按（设备，ts）去重、窗口外与乱序、上下线计数、状态编码往返。 */
class DeviceCounterProcessorTest {

    private final DeviceCounterProcessor processor = new DeviceCounterProcessor();
    private final InMemoryEffects effects = new InMemoryEffects();
    private final SlotState slot = new SlotState(0);

    private static DeviceEvent prop(long ts, int props) {
        Map<String, Object> p = new HashMap<>();
        for (int i = 0; i < props; i++) {
            p.put("p" + i, 1);
        }
        return new DeviceEvent("1-0", 1, "pk", "dk", MessageType.PROPERTY, ts, ts, p, false);
    }

    private static DeviceEvent presence(MessageType type, long ts) {
        return new DeviceEvent("1-0", 1, "pk", "dk", type, ts, ts, Map.of(), false);
    }

    private Counter feed(Counter c, DeviceEvent e) {
        return processor.onMessage(e, "default", c, effects.create(slot, "dk", processor.id()));
    }

    @Test
    void duplicateTsNotCountedTwice() {
        Counter c = feed(null, prop(1000, 2));
        c = feed(c, prop(2000, 2));
        c = feed(c, prop(2000, 2));
        c = feed(c, prop(1000, 2));
        assertThat(c.messages()).isEqualTo(4);
        assertThat(c.rawProperties()).isEqualTo(8);
        assertThat(c.dedupProperties()).isEqualTo(4);
        assertThat(c.maxTs()).isEqualTo(2000);
    }

    @Test
    void olderTsWithinWindowDedupedOutsideCounted() {
        long base = 10_000_000L;
        Counter c = feed(null, prop(base, 1));
        // 乱序的新点（窗口内、从未见过）计入；同一点重发是重复
        c = feed(c, prop(base - 1000, 1));
        c = feed(c, prop(base - 1000, 1));
        assertThat(c.dedupProperties()).isEqualTo(2);
        // 推进 maxTs 超过窗口后，原先的点滑出窗口：重发会被再次计入
        c = feed(c, prop(base + Counter.WINDOW_MS + 5000, 1));
        assertThat(c.dedupProperties()).isEqualTo(3);
        c = feed(c, prop(base, 1));
        assertThat(c.dedupProperties()).isEqualTo(4);
        // 窗口内的最新点仍被识别为重复
        c = feed(c, prop(base + Counter.WINDOW_MS + 5000, 1));
        assertThat(c.dedupProperties()).isEqualTo(4);
    }

    @Test
    void recentWindowIsBounded() {
        Counter c = Counter.empty();
        for (int i = 0; i < Counter.MAX_RECENT + 500; i++) {
            c = c.apply(prop(1000L + i, 1));
        }
        assertThat(c.recentTs()).hasSize(Counter.MAX_RECENT);
        assertThat(c.dedupProperties()).isEqualTo(Counter.MAX_RECENT + 500);
    }

    @Test
    void presenceCountsConnectsAndDisconnects() {
        Counter c = feed(null, presence(MessageType.PRESENCE_CONNECTED, 1));
        c = feed(c, presence(MessageType.PRESENCE_DISCONNECTED, 2));
        c = feed(c, presence(MessageType.PRESENCE_CONNECTED, 3));
        assertThat(c.connects()).isEqualTo(2);
        assertThat(c.disconnects()).isEqualTo(1);
        assertThat(c.messages()).isZero();
        assertThat(c.maxTs()).isEqualTo(Long.MIN_VALUE);
    }

    @Test
    void encodeDecodeRoundTrip() {
        Counter c = feed(null, prop(1000, 3));
        c = feed(c, presence(MessageType.PRESENCE_CONNECTED, 5));
        assertThat(processor.decode(processor.encode(c))).isEqualTo(c);
    }

    @Test
    void usesFixedInstanceKeyAndNoEffects() {
        assertThat(processor.instanceKeys(prop(1, 1))).containsExactly("default");
        feed(null, prop(1000, 300));
        assertThat(effects.effectKeys()).isEmpty();
    }
}
