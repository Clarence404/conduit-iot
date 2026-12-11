package dev.conduit.common.bus;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link BusLayout} 单元测试：流键格式、设备到流的映射与旧单流的特殊处理。 */
class BusLayoutTest {

    @Test
    void keyFormatIncludesEpochAndIndex() {
        assertThat(BusLayout.key(3, 31)).isEqualTo("conduit:stream:up:e3:31");
        BusLayout layout = new BusLayout(3, 32, null, null, 1L);
        assertThat(layout.streamKey(31)).isEqualTo("conduit:stream:up:e3:31");
        assertThat(layout.currentKeys()).hasSize(32).startsWith("conduit:stream:up:e3:0");
    }

    @Test
    void keyForAgreesWithBusSlots() {
        BusLayout layout = new BusLayout(1, 16, null, null, 1L);
        for (int i = 0; i < 500; i++) {
            String dk = "dev-" + i;
            int expected = BusSlots.streamOf(BusSlots.slotOf(dk), 16);
            assertThat(layout.keyFor(dk)).isEqualTo(BusLayout.key(1, expected));
        }
    }

    @Test
    void prevEpochZeroIsLegacySingleStream() {
        BusLayout layout = new BusLayout(1, 16, 0L, 1, 1L);
        assertThat(layout.prevKeys()).containsExactly(BusLayout.LEGACY_KEY);
        assertThat(layout.prevStreamKey(0)).isEqualTo(BusLayout.LEGACY_KEY);
        assertThat(BusLayout.LEGACY_KEY).isEqualTo("conduit:stream:up");
    }

    @Test
    void prevKeysUseEpochKeysAndEmptyWithoutPrev() {
        assertThat(new BusLayout(3, 32, 2L, 16, 1L).prevKeys()).hasSize(16).startsWith("conduit:stream:up:e2:0");
        assertThat(new BusLayout(1, 16, null, null, 1L).prevKeys()).isEqualTo(List.of());
    }

    @Test
    void rejectsInvalidStreamCountsAndInconsistentPrev() {
        assertThatThrownBy(() -> new BusLayout(1, 12, null, null, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BusLayout(0, 1, null, null, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BusLayout(2, 2, 1L, null, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BusLayout(2, 2, 1L, 3, 1L)).isInstanceOf(IllegalArgumentException.class);
    }
}
