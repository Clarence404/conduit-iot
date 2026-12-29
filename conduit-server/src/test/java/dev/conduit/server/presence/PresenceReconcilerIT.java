package dev.conduit.server.presence;

import dev.conduit.common.presence.ConnectedDevices;
import dev.conduit.server.pipeline.PipelineRunner;
import dev.conduit.server.support.IntegrationTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 在线状态核对的完整链路（V0.8-D）：连接名单 → 改正消息 → 流水线 → 在线状态；同一轮只核对一次，停用设备不核对，
 * 核对之后真正发生的上下线不会被改正消息覆盖。
 */
class PresenceReconcilerIT extends IntegrationTestBase {

    @Autowired
    PresenceReconciler reconciler;
    @Autowired
    PresenceStore presence;
    @Autowired
    StringRedisTemplate redis;
    @Autowired
    PipelineRunner runner;

    ConnectedDevices connected;
    final long now = System.currentTimeMillis();

    @BeforeEach
    void setUp() {
        connected = new ConnectedDevices(redis);
        redis.delete("conduit:mqtt:connected");
        drain();
    }

    private void drain() {
        while (runner.pollOnce() > 0) {
            // 处理到读空
        }
    }

    private void rounds(List<String> keys) {
        assertThat(connected.publish(now - 300_000, keys, Duration.ofMinutes(2))).isTrue();
        assertThat(connected.publish(now, keys, Duration.ofMinutes(2))).isTrue();
    }

    private boolean online(TestDevice d) {
        return presence.get(d.deviceKey()).map(Presence::online).orElse(false);
    }

    @Test
    void correctsBothDirectionsOncePerRound() {
        TestDevice stuckOnline = createDevice(defaultTenantId(), "ENABLED");
        TestDevice stuckOffline = createDevice(defaultTenantId(), "ENABLED");
        TestDevice fine = createDevice(defaultTenantId(), "ENABLED");
        TestDevice disabled = createDevice(defaultTenantId(), "DISABLED");
        long old = now - 3_600_000;
        presence.apply(stuckOnline.deviceKey(), true, old, "10.0.0.1");
        presence.apply(stuckOffline.deviceKey(), false, old, "");
        presence.apply(fine.deviceKey(), true, old, "10.0.0.2");
        rounds(List.of(stuckOffline.deviceKey(), fine.deviceKey(), disabled.deviceKey()));

        PresenceReconciler.Result result = reconciler.runOnce();
        assertThat(result).isNotNull();
        drain();

        assertThat(online(stuckOnline)).isFalse();
        assertThat(online(stuckOffline)).isTrue();
        assertThat(online(fine)).isTrue();
        assertThat(online(disabled)).isFalse();
        assertThat(presence.get(fine.deviceKey()).orElseThrow().since()).isEqualTo(old);
        assertThat(reconciler.runOnce()).isNull();
    }

    /** 名单取完之后设备才真正断开、又连上：改正消息晚到也不能覆盖。 */
    @Test
    void laterRealEventsWin() {
        TestDevice d = createDevice(defaultTenantId(), "ENABLED");
        presence.apply(d.deviceKey(), true, now - 3_600_000, "10.0.0.1");
        rounds(List.of("nobody"));
        reconciler.runOnce();
        presence.apply(d.deviceKey(), true, now + 1000, "10.0.0.1");
        drain();
        assertThat(online(d)).isTrue();
    }

    @Test
    void needsTwoRoundsFarEnoughApart() {
        assertThat(connected.publish(now, List.of("a"), Duration.ofMinutes(2))).isTrue();
        assertThat(connected.rounds()).isEmpty();
        assertThat(connected.publish(now + 1000, List.of("a"), Duration.ofMinutes(2))).isFalse();
        assertThat(connected.rounds()).isEmpty();
        assertThat(connected.publish(now + 300_000, List.of("b"), Duration.ofMinutes(2))).isTrue();
        assertThat(connected.rounds()).contains(new ConnectedDevices.Rounds(now, now + 300_000));
        assertThat(connected.contains(now + 300_000, List.of("a", "b"))).containsExactly(false, true);
    }
}
