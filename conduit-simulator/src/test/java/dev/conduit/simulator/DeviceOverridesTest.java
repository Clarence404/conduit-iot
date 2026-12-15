package dev.conduit.simulator;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link DeviceOverrides} 的行为：指令改变状态后，读数随之变化；默认状态下原样透传。 */
class DeviceOverridesTest {

    private static final ReadingSource WATER = (ts, s) -> Map.of("flow", 3.5, "totalVol", 100.0, "valve", 1L);
    private static final ReadingSource INVERTER = (ts, s) -> Map.of("pac", 90.0, "eday", 12.0);

    @Test
    void defaultStateLeavesReadingsUntouched() {
        DeviceOverrides state = new DeviceOverrides(100.0);

        assertThat(state.wrap(WATER, "智能水表").next(1L, 1.0)).isEqualTo(WATER.next(1L, 1.0));
        assertThat(state.wrap(INVERTER, "光伏逆变器").next(1L, 1.0)).isEqualTo(INVERTER.next(1L, 1.0));
    }

    @Test
    void closedValveZeroesFlowAndValve() {
        DeviceOverrides state = new DeviceOverrides(null);
        ReadingSource wrapped = state.wrap(WATER, "智能水表");

        state.setValveOpen(false);
        Map<String, Object> closed = wrapped.next(1L, 1.0);

        assertThat(((Number) closed.get("flow")).doubleValue()).isZero();
        assertThat(((Number) closed.get("valve")).longValue()).isZero();
        assertThat(closed.get("totalVol")).isEqualTo(100.0);

        state.setValveOpen(true);
        Map<String, Object> reopened = wrapped.next(2L, 1.0);
        assertThat(reopened.get("flow")).isEqualTo(3.5);
        assertThat(((Number) reopened.get("valve")).longValue()).isEqualTo(1L);
    }

    @Test
    void powerLimitCapsPacAtPacMaxShare() {
        DeviceOverrides state = new DeviceOverrides(100.0);
        state.setPowerLimitPercent(80);

        Map<String, Object> out = state.wrap(INVERTER, "光伏逆变器").next(1L, 1.0);

        assertThat(((Number) out.get("pac")).doubleValue()).isEqualTo(80.0);
        assertThat(out.get("eday")).isEqualTo(12.0);
    }

    @Test
    void powerLimitWithoutPacMaxScalesTheOriginalValue() {
        DeviceOverrides state = new DeviceOverrides(null);
        state.setPowerLimitPercent(50);

        assertThat(((Number) state.wrap(INVERTER, "光伏逆变器").next(1L, 1.0).get("pac")).doubleValue())
                .isEqualTo(45.0);
    }

    @Test
    void otherProductsAreNotAffected() {
        DeviceOverrides state = new DeviceOverrides(100.0);
        state.setValveOpen(false);
        state.setPowerLimitPercent(10);

        assertThat(state.wrap(WATER, "三相电表（演示）").next(1L, 1.0)).isEqualTo(WATER.next(1L, 1.0));
    }

    private static final ReadingSource CONTROLLER =
            (ts, s) -> Map.of("oilTemp", 60.0, "fanState", 1L, "overTemp", false);

    @Test
    void overheatingControllerExceeds90ForFourMinutesEveryTenMinutes() {
        DeviceOverrides state = new DeviceOverrides();
        state.setOverheating("tc-01");
        ReadingSource wrapped = state.wrap(CONTROLLER, "变压器温控器");
        long cycle = DeviceOverrides.OVERHEAT_CYCLE_MILLIS;
        long start = 1_764_000_000_000L - Math.floorMod(1_764_000_000_000L, cycle);

        long hotMs = 0;
        for (long t = start; t < start + cycle; t += 1000) {
            Map<String, Object> r = wrapped.next(t, 1.0);
            double temp = ((Number) r.get("oilTemp")).doubleValue();
            if (temp > 90) {
                hotMs += 1000;
                assertThat(temp).isBetween(92.0, 95.0);
                // 默认超温阈值 100 ℃：越过告警规则的 90 ℃，但设备自身的超温告警不触发
                assertThat(r.get("overTemp")).isEqualTo(false);
            } else {
                assertThat(temp).isEqualTo(60.0);
            }
            // 每个周期同一时刻取值相同
            assertThat(wrapped.next(t + cycle, 1.0).get("oilTemp")).isEqualTo(r.get("oilTemp"));
        }
        assertThat(hotMs).isEqualTo(4 * 60_000L);
    }

    @Test
    void controllerIsNotOverheatingByDefault() {
        DeviceOverrides state = new DeviceOverrides();
        ReadingSource wrapped = state.wrap(CONTROLLER, "变压器温控器");

        for (long t = 0; t < DeviceOverrides.OVERHEAT_CYCLE_MILLIS; t += 1000) {
            assertThat(wrapped.next(t, 1.0).get("oilTemp")).isEqualTo(60.0);
        }
    }
}
