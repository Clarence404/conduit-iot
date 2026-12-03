package dev.conduit.server.shadow;

import dev.conduit.server.presence.Presence;
import dev.conduit.server.presence.PresenceStore;
import dev.conduit.server.tenant.system.ShadowSweepMapper;
import dev.conduit.server.tenant.system.ShadowSweepMapper.DueShadow;
import dev.conduit.server.thingmodel.ThingModelCache;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 清扫的分页与游标：离线积压不能挡住后面的在线设备；每轮最多 batch 台在线设备；游标跨轮推进、到头回绕；
 * 单台失败不影响其余设备。数据库与 Redis 用替身，按设备 id 模拟 findDue 的分页语义。
 */
class ShadowResendSweeperTest {

    private static final Instant NOW = Instant.parse("2026-12-03T08:00:00Z");

    ShadowSweepMapper mapper = mock(ShadowSweepMapper.class);
    ShadowStore store = mock(ShadowStore.class);
    ShadowPublisher publisher = mock(ShadowPublisher.class);
    PresenceStore presence = mock(PresenceStore.class);
    ThingModelCache thingModels = mock(ThingModelCache.class);
    /** 全部到期行（按 id 升序）与在线设备。 */
    List<DueShadow> due = new ArrayList<>();
    Set<String> onlineKeys = new java.util.HashSet<>();

    private ShadowResendSweeper sweeper(int batch) {
        return new ShadowResendSweeper(mapper, store, publisher, presence, thingModels,
                new ShadowProperties(Duration.ofSeconds(10), batch, Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofSeconds(5)),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @BeforeEach
    void setUp() {
        when(mapper.findDue(any(), anyDouble(), anyDouble(), anyLong(), anyInt())).thenAnswer(inv -> {
            long after = inv.getArgument(3);
            int limit = inv.getArgument(4);
            return due.stream().filter(r -> r.deviceId() > after).limit(limit).toList();
        });
        when(presence.getAll(any())).thenAnswer(inv -> {
            Map<String, Presence> m = new HashMap<>();
            for (String k : inv.<List<String>>getArgument(0)) {
                if (onlineKeys.contains(k)) {
                    m.put(k, new Presence(true, 1L, ""));
                }
            }
            return m;
        });
        when(thingModels.find(anyString())).thenReturn(Optional.empty());
        when(store.find(anyLong())).thenAnswer(inv -> {
            DeviceShadow s = new DeviceShadow();
            s.setDeviceId(inv.getArgument(0));
            return Optional.of(s);
        });
        when(publisher.publish(any(), anyString(), anyString(), anyMap(), any(), anyBoolean())).thenReturn(true);
        when(mapper.isSendable(anyLong(), anyLong())).thenReturn(true);
    }

    private void rows(int from, int to, boolean online) {
        for (int i = from; i <= to; i++) {
            due.add(new DueShadow(1L, i, "dk" + i, "pk", 1, 0));
            if (online) {
                onlineKeys.add("dk" + i);
            }
        }
    }

    @Test
    void deviceDisabledAfterFindDueIsNotSent() {
        rows(1, 2, true);
        when(mapper.isSendable(1L, 1L)).thenReturn(false);

        ShadowResendSweeper.Result r = sweeper(5).runOnce();

        assertThat(r.sent()).isEqualTo(1);
        verify(publisher, never()).publish(any(), anyString(), eq("dk1"), anyMap(), any(), anyBoolean());
        verify(publisher).publish(any(), anyString(), eq("dk2"), anyMap(), any(), anyBoolean());
    }

    @Test
    void offlineBacklogDoesNotStarveOnlineDevices() {
        rows(1, 25, false);
        rows(26, 26, true);
        ShadowResendSweeper s = sweeper(5);

        ShadowResendSweeper.Result r = s.runOnce();

        assertThat(r.sent()).isEqualTo(1);
        verify(publisher).publish(any(), eq("pk"), eq("dk26"), anyMap(), eq(NOW), eq(false));
    }

    @Test
    void atMostBatchOnlineDevicesPerRoundAndCursorAdvances() {
        rows(1, 7, true);
        ShadowResendSweeper s = sweeper(3);

        assertThat(s.runOnce().online()).isEqualTo(3);
        verify(publisher).publish(any(), anyString(), eq("dk3"), anyMap(), any(), anyBoolean());
        verify(publisher, never()).publish(any(), anyString(), eq("dk4"), anyMap(), any(), anyBoolean());

        assertThat(s.runOnce().online()).isEqualTo(3);
        verify(publisher).publish(any(), anyString(), eq("dk6"), anyMap(), any(), anyBoolean());

        // 第三轮：dk7 之后到末尾，回绕到开头继续，直到回到本轮起点
        ShadowResendSweeper.Result third = s.runOnce();
        assertThat(third.online()).isEqualTo(3);
        verify(publisher).publish(any(), anyString(), eq("dk7"), anyMap(), any(), anyBoolean());
        verify(publisher, times(2)).publish(any(), anyString(), eq("dk1"), anyMap(), any(), anyBoolean());
    }

    @Test
    void wrapStopsAtRoundStart() {
        rows(1, 4, false);
        ShadowResendSweeper s = sweeper(3);
        s.runOnce();                       // 扫 1～3，再 4，到末尾
        ShadowResendSweeper.Result r = s.runOnce();
        // 每行在一轮里最多看一次
        assertThat(r.due()).isLessThanOrEqualTo(4);
        assertThat(r.online()).isZero();
    }

    @Test
    void failureOfOneDeviceDoesNotStopOthers() {
        rows(1, 3, true);
        when(publisher.publish(any(), anyString(), eq("dk2"), anyMap(), any(), anyBoolean()))
                .thenThrow(new IllegalStateException("redis down"));

        ShadowResendSweeper.Result r = sweeper(10).runOnce();

        assertThat(r.sent()).isEqualTo(2);
        assertThat(r.failed()).isEqualTo(1);
    }

    @Test
    void nothingDueIsANoop() {
        ShadowResendSweeper.Result r = sweeper(10).runOnce();
        assertThat(r).isEqualTo(new ShadowResendSweeper.Result(0, 0, 0, 0));
        verify(presence, never()).getAll(any());
    }
}
