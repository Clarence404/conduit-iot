package dev.conduit.server.presence;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 在线状态核对的判断规则（V0.8-D）：只有状态够旧、连续两轮名单都相反时才改。 */
class PresenceReconcilerTest {

    private static final long PREVIOUS = 1_800_000_000_000L;
    private static final String OLD = Long.toString(PREVIOUS - 3_600_000);
    private static final String FRESH = Long.toString(PREVIOUS + 1);

    private static Boolean decide(String online, String since, String lastSeen, String via, boolean before, boolean now) {
        return PresenceReconciler.decide(new String[]{online, since, lastSeen, via}, before, now, PREVIOUS);
    }

    @Test
    void correctsOnlyWhenBothRoundsContradictAnOldState() {
        assertThat(decide("true", OLD, OLD, "direct", false, false)).isFalse();
        assertThat(decide("true", OLD, null, null, false, false)).isFalse();
        assertThat(decide("false", OLD, OLD, "direct", true, true)).isTrue();
        assertThat(decide(null, null, null, null, true, true)).isTrue(); // 连着却没有记录
    }

    @Test
    void leavesConsistentStatesAlone() {
        assertThat(decide("true", OLD, OLD, "direct", true, true)).isNull();
        assertThat(decide("false", OLD, OLD, "direct", false, false)).isNull();
        assertThat(decide(null, null, null, null, false, false)).isNull();
    }

    @Test
    void leavesDevicesThatChangedRecentlyAlone() {
        assertThat(decide("true", OLD, OLD, "direct", true, false)).isNull();
        assertThat(decide("false", OLD, OLD, "direct", false, true)).isNull();
        assertThat(decide("true", FRESH, OLD, "direct", false, false)).isNull();
        assertThat(decide("false", FRESH, OLD, "direct", true, true)).isNull();
    }

    /** 还在上报数据的、经网关接入的，都不能因为没有自己的连接而改成离线。 */
    @Test
    void neverTakesReportingOrGatewayDevicesOffline() {
        assertThat(decide("true", OLD, FRESH, "direct", false, false)).isNull();
        assertThat(decide("true", OLD, OLD, "gateway:gw-1", false, false)).isNull();
    }
}
