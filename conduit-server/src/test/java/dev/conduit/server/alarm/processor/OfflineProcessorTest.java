package dev.conduit.server.alarm.processor;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.AlarmEffects;
import dev.conduit.server.alarm.AlarmRule;
import dev.conduit.server.alarm.AlarmRuleCache;
import dev.conduit.server.alarm.AlarmWriter;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.alarm.RuleParams.OfflineParams;
import dev.conduit.server.alarm.RuleType;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.InMemoryEffects;
import dev.conduit.server.rules.runtime.ProcessorRegistry;
import dev.conduit.server.rules.runtime.SlotEngine;
import dev.conduit.server.rules.runtime.SlotState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 离线超时处理器（V0.5-B spec 3.3、4.3）：经 {@link SlotEngine} + {@link InMemoryEffects} 驱动，规则缓存与设备映射是假的。
 * 规则 7：离线 5 分钟，设备 dk（id 55）。
 */
class OfflineProcessorTest {

    private static final long TENANT = 1;
    private static final long RULE = 7;
    private static final long DEVICE_ID = 55;
    private static final long T0 = 1_800_000_000_000L;
    private static final long MIN = 60_000L;

    private AlarmRuleCache rules;
    private AlarmWriter writer;
    private OfflineProcessor processor;
    private SlotEngine engine;
    private InMemoryEffects effects;
    private SlotState slot;
    private int seq;

    @BeforeEach
    void setUp() {
        rules = mock(AlarmRuleCache.class);
        DeviceScopeCache scopes = mock(DeviceScopeCache.class);
        writer = mock(AlarmWriter.class);
        when(scopes.of(TENANT, "dk")).thenReturn(new DeviceScope(DEVICE_ID, 2, 3, ZoneId.of("Asia/Shanghai")));
        processor = new OfflineProcessor(new RuleProcessorSupport(rules, scopes), new AlarmEffects(writer));
        useRule(rule(1, true));
        effects = new InMemoryEffects();
        engine = new SlotEngine(new ProcessorRegistry(List.of(processor)), effects);
        slot = new SlotState(0);
    }

    private static AlarmRule rule(long version, boolean enabled) {
        return new AlarmRule(RULE, TENANT, 100, "pk", null, null, "设备离线", RuleType.OFFLINE, Severity.MAJOR,
                enabled, new OfflineParams(5), List.of(), version);
    }

    private void useRule(AlarmRule r) {
        when(rules.applicable(eq(TENANT), eq("pk"), any(), eq(RuleType.OFFLINE))).thenReturn(List.of(r));
        when(rules.get(TENANT, RULE)).thenReturn(Optional.of(r));
        when(rules.byId(RULE)).thenReturn(Optional.of(r));
    }

    private void send(MessageType type, long ts, Map<String, Object> props) {
        seq++;
        engine.apply(slot, new DeviceEvent(seq + "-0", TENANT, "pk", "dk", type, ts, ts, props, false));
    }

    private void disconnect(long ts) {
        send(MessageType.PRESENCE_DISCONNECTED, ts, Map.of());
    }

    private void connect(long ts) {
        send(MessageType.PRESENCE_CONNECTED, ts, Map.of());
    }

    private static String opened(long at) {
        return "alarm:" + RULE + ":dk:OPENED:" + at;
    }

    private static String recovered(long at) {
        return "alarm:" + RULE + ":dk:RECOVERED:" + at;
    }

    @Test
    void disconnectSchedulesTimerAtSincePlusN() {
        disconnect(T0);
        assertThat(slot.timers()).hasSize(1);
        assertThat(slot.timers().get(0).fireAt()).isEqualTo(T0 + 5 * MIN);
        assertThat(slot.timers().get(0).instanceKey()).isEqualTo("7");
        assertThat(effects.effectKeys()).isEmpty();
    }

    @Test
    void timerOpensWithFireAtAsTime() {
        disconnect(T0);
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN));
        verify(writer).open(eq(opened(T0 + 5 * MIN)), any(AlarmRule.class), eq(DEVICE_ID), eq(T0 + 5 * MIN),
                any(), any());
    }

    @Test
    void connectBeforeTimerCancels() {
        disconnect(T0);
        connect(T0 + 2 * MIN);
        assertThat(slot.timers()).isEmpty();
        engine.fireDue(slot, T0 + 10 * MIN);
        assertThat(effects.effectKeys()).isEmpty();
    }

    @Test
    void connectAfterOpenRecoversAtConnectTs() {
        disconnect(T0);
        engine.fireDue(slot, T0 + 6 * MIN);
        connect(T0 + 8 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN), recovered(T0 + 8 * MIN));
    }

    @Test
    void lateConnectAfterOpenYieldsOpenThenRecover() {
        // 积压：上线事件晚于定时器到达，时间线如实记录「开、随即恢复」
        disconnect(T0);
        engine.fireDue(slot, T0 + 5 * MIN);
        connect(T0 + 5 * MIN + 1);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN), recovered(T0 + 5 * MIN + 1));
    }

    @Test
    void dataMessagesDoNotMarkOnline() {
        disconnect(T0);
        send(MessageType.PROPERTY, T0 + MIN, Map.of("oilTemp", 1.0));
        assertThat(slot.timers()).hasSize(1);
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN));
    }

    @Test
    void timerIgnoredWhenRuleDisabledOrVersionChanged() {
        disconnect(T0);
        useRule(rule(1, false));
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).isEmpty();

        setUp();
        disconnect(T0);
        useRule(rule(2, true));
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).isEmpty();
    }

    @Test
    void connectOlderThanOfflineSinceIgnored() {
        disconnect(T0);
        // 乱序的上线事件（ts 小于离线起点）不取消定时器
        send(MessageType.PRESENCE_CONNECTED, T0 - MIN, Map.of());
        assertThat(slot.timers()).hasSize(1);
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN));
    }

    @Test
    void stateEncodingRoundTrips() {
        OfflineState s = new OfflineState(TENANT, 3, T0, true);
        assertThat(OfflineState.decode(s.encode())).isEqualTo(s);
    }
}
