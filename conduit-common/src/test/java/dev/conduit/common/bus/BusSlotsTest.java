package dev.conduit.common.bus;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link BusSlots} 的单元测试：哈希参考值、跨语言向量、翻倍扩容性质。 */
class BusSlotsTest {

    private static int h(String s) {
        return BusSlots.murmur3(s.getBytes(StandardCharsets.UTF_8), 0);
    }

    @Test
    void murmur3MatchesReferenceVectors() {
        assertThat(h("")).isEqualTo(0);
        assertThat(h("hello")).isEqualTo(0x248bfa47);
        assertThat(h("hello, world")).isEqualTo(0x149bbb7f);
        assertThat(h("The quick brown fox jumps over the lazy dog")).isEqualTo(0x2e4ff723);
    }

    /** 与 docs/script/bus/bus_slot.py 的 --self-test 使用同一组常量。 */
    @Test
    void slotOfFixedVectors() {
        assertThat(BusSlots.slotOf("demo-meter-0001")).isEqualTo(263);
        assertThat(BusSlots.slotOf("SN-2026.12_A-9")).isEqualTo(442);
        assertThat(BusSlots.slotOf("abcd")).isEqualTo(874);
        assertThat(BusSlots.slotOf("demo-retired-northwest-energy")).isEqualTo(779);
    }

    @Test
    void doublingSplitsEveryStreamInTwo() {
        for (int s = 1; s <= 512; s *= 2) {
            for (int slot = 0; slot < BusSlots.SLOTS; slot++) {
                int before = BusSlots.streamOf(slot, s);
                assertThat(BusSlots.streamOf(slot, 2 * s)).isIn(before, before + s);
            }
        }
    }

    @Test
    void validStreamCount() {
        assertThat(BusSlots.validStreamCount(1)).isTrue();
        assertThat(BusSlots.validStreamCount(16)).isTrue();
        assertThat(BusSlots.validStreamCount(1024)).isTrue();
        assertThat(BusSlots.validStreamCount(0)).isFalse();
        assertThat(BusSlots.validStreamCount(3)).isFalse();
        assertThat(BusSlots.validStreamCount(2048)).isFalse();
    }

    @Test
    void nullKeyGoesToSlot0() {
        assertThat(BusSlots.slotOf(null)).isZero();
    }
}
