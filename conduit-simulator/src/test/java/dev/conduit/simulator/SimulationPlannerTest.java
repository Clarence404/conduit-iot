package dev.conduit.simulator;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 间歇在线设备的挑选与 8 分钟在线 / 2 分钟离线的周期。 */
class SimulationPlannerTest {

    private static DeviceCredentials dev(String key) {
        return new DeviceCredentials("pk", key, "s");
    }

    private static PropertyDef prop(String id, boolean writable) {
        return new PropertyDef(id, id, "INT", null, null, null, null, List.of(), writable);
    }

    @Test
    void intermittentPicksLastDevicesByKey() {
        List<DeviceCredentials> devices = List.of(dev("d-03"), dev("d-01"), dev("d-02"), dev("d-04"));
        List<PropertyDef> writable = List.of(prop("a", false), prop("b", true));
        List<PropertyDef> readOnly = List.of(prop("a", false));

        assertThat(SimulationPlanner.intermittentKeys(devices, writable, 1)).isEqualTo(Set.of("d-04"));
        assertThat(SimulationPlanner.intermittentKeys(devices, writable, 2)).isEqualTo(Set.of("d-03", "d-04"));
        assertThat(SimulationPlanner.intermittentKeys(devices, writable, 0)).isEmpty();
        assertThat(SimulationPlanner.intermittentKeys(devices, readOnly, 1)).isEmpty();
        assertThat(SimulationPlanner.intermittentKeys(devices, writable, 99)).hasSize(4);
    }

    @Test
    void firstInverterByKeyRejectsRotation() {
        List<DeviceCredentials> devices = List.of(dev("d-03"), dev("d-01"), dev("d-02"));

        assertThat(SimulationPlanner.rejectingKeys("光伏逆变器", devices)).isEqualTo(Set.of("d-01"));
        assertThat(SimulationPlanner.rejectingKeys("智能水表", devices)).isEmpty();
        assertThat(SimulationPlanner.rejectingKeys("光伏逆变器", List.of())).isEmpty();
    }

    @Test
    void secondInverterByKeyFailsInstall() {
        List<DeviceCredentials> devices = List.of(dev("d-03"), dev("d-01"), dev("d-02"));

        assertThat(SimulationPlanner.failingInstallKeys("光伏逆变器", devices)).isEqualTo(Set.of("d-02"));
        assertThat(SimulationPlanner.failingInstallKeys("智能水表", devices)).isEmpty();
        assertThat(SimulationPlanner.failingInstallKeys("光伏逆变器", List.of(dev("d-01")))).isEmpty();
    }

    @Test
    void firstTemperatureControllerByKeyOverheats() {
        List<DeviceCredentials> devices = List.of(dev("d-03"), dev("d-01"), dev("d-02"));

        assertThat(SimulationPlanner.overheatingKeys("变压器温控器", devices)).isEqualTo(Set.of("d-01"));
        assertThat(SimulationPlanner.overheatingKeys("智能水表", devices)).isEmpty();
        assertThat(SimulationPlanner.overheatingKeys("变压器温控器", List.of())).isEmpty();
    }

    @Test
    void intermittentScheduleIs8On2Off() {
        long cycle = IntermittentSchedule.CYCLE_MILLIS;
        long start = 1_764_000_000_000L - Math.floorMod(1_764_000_000_000L, cycle);
        long onlineMs = 0;
        for (long t = start; t < start + cycle; t += 1000) {
            if (IntermittentSchedule.online("d-04", t)) {
                onlineMs += 1000;
            }
        }
        assertThat(onlineMs).isEqualTo(8 * 60_000L);
        // 每个周期同一时刻状态相同
        assertThat(IntermittentSchedule.online("d-04", start + 123_000))
                .isEqualTo(IntermittentSchedule.online("d-04", start + cycle + 123_000));
    }

    @Test
    void intermittentPhasesAreStaggered() {
        long distinct = java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> IntermittentSchedule.phaseOffset("device-" + i)).distinct().count();
        assertThat(distinct).isGreaterThan(10);
    }

    @Test
    void intermittentGatewaysAreTheLastByKeyButNeverTheOnlyOne() {
        List<DeviceCredentials> two = List.of(dev("demo-gw-02"), dev("demo-gw-01"));

        assertThat(SimulationPlanner.intermittentGatewayKeys(two, 1)).isEqualTo(Set.of("demo-gw-02"));
        assertThat(SimulationPlanner.intermittentGatewayKeys(two, 5)).isEqualTo(Set.of("demo-gw-02"));
        assertThat(SimulationPlanner.intermittentGatewayKeys(two, 0)).isEmpty();
        assertThat(SimulationPlanner.intermittentGatewayKeys(List.of(dev("demo-gw-01")), 1)).isEmpty();
    }
}
