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
    private DeviceScopeCache scopes;
    private AlarmWriter writer;
    private OfflineProcessor processor;
    private SlotEngine engine;
    private InMemoryEffects effects;
    private SlotState slot;
    private int seq;

    @BeforeEach
    void setUp() {
        rules = mock(AlarmRuleCache.class);
        scopes = mock(DeviceScopeCache.class);
        writer = mock(AlarmWriter.class);
        when(scopes.of(TENANT, "dk")).thenReturn(new DeviceScope(DEVICE_ID, 2, 3, ZoneId.of("Asia/Shanghai")));
        processor = new OfflineProcessor(new RuleProcessorSupport(rules, scopes), new AlarmEffects(writer));
        useRule(rule(1, true));
        effects = new InMemoryEffects();
        engine = new SlotEngine(new ProcessorRegistry(List.of(processor)), effects);
        slot = new SlotState(0);
    }

    private static AlarmRule rule(long version, boolean enabled) {
        return rule(version, enabled, 5);
    }

    private static AlarmRule rule(long version, boolean enabled, int minutes) {
        return new AlarmRule(RULE, TENANT, 100, "pk", null, null, "设备离线", RuleType.OFFLINE, Severity.MAJOR,
                enabled, new OfflineParams(minutes), List.of(), version);
    }

    private void useRule(AlarmRule r) {
        when(rules.hasAny(TENANT, "pk", RuleType.OFFLINE)).thenReturn(true);
        when(rules.applicable(eq(TENANT), eq("pk"), any(), eq(RuleType.OFFLINE))).thenReturn(List.of(r));
        when(rules.get(TENANT, RULE)).thenReturn(Optional.of(r));
        when(rules.byId(RULE)).thenReturn(Optional.of(r));
    }

    private void send(MessageType type, long ts, Map<String, Object> props) {
        send(type, ts, ts, props);
    }

    private void send(MessageType type, long ts, long receivedAt, Map<String, Object> props) {
        seq++;
        engine.apply(slot, new DeviceEvent(seq + "-0", TENANT, "pk", "dk", type, ts, receivedAt, props, false));
    }

    private OfflineState state() {
        SlotState.Entry e = slot.entry("dk", OfflineProcessor.ID, Long.toString(RULE));
        return e == null ? null : (OfflineState) e.state();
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
    void dataWithinGraceOrFromBeforeOfflineDoesNotMarkOnline() {
        disconnect(T0);
        // 离线起点之后 10 秒内收到的数据（断开前发出、稍晚送达）不算上线证据
        send(MessageType.PROPERTY, T0 + 5_000, T0 + 5_000, Map.of("oilTemp", 1.0));
        // 积压中晚到、但设备时间早于离线起点的数据同样不算
        send(MessageType.PROPERTY, T0 - MIN, T0 + 2 * MIN, Map.of("oilTemp", 1.0));
        assertThat(slot.timers()).hasSize(1);
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN));
    }

    @Test
    void nonPropertyMessagesAreNotOnlineEvidence() {
        disconnect(T0);
        // 平台自己产生或接收时间代替设备时间的消息（发送报告、回执、事件）不算数据上线证据
        for (MessageType type : new MessageType[]{MessageType.COMMAND_DISPATCH, MessageType.COMMAND_REPLY, MessageType.EVENT}) {
            send(type, T0 + MIN, T0 + MIN, Map.of());
        }
        assertThat(slot.timers()).hasSize(1);
        assertThat(state().offlineSince()).isEqualTo(T0);
        engine.fireDue(slot, T0 + 6 * MIN);
        // 告警开着时这类消息也不得恢复
        send(MessageType.COMMAND_DISPATCH, T0 + 7 * MIN, T0 + 7 * MIN, Map.of());
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN));
        assertThat(state().open()).isTrue();
    }

    @Test
    void dataAfterOfflineMarksOnlineAndRecovers() {
        disconnect(T0);
        // N 之内来了数据：视为已上线，取消定时器，不开告警
        send(MessageType.PROPERTY, T0 + MIN, Map.of("oilTemp", 1.0));
        assertThat(slot.timers()).isEmpty();
        engine.fireDue(slot, T0 + 10 * MIN);
        assertThat(effects.effectKeys()).isEmpty();

        // 告警开着之后来了数据：恢复，时刻 = 平台接收时间
        disconnect(T0 + 20 * MIN);
        engine.fireDue(slot, T0 + 26 * MIN);
        send(MessageType.PROPERTY, T0 + 27 * MIN, T0 + 28 * MIN, Map.of("oilTemp", 1.0));
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 25 * MIN), recovered(T0 + 28 * MIN));
        assertThat(state().offlineSince()).isEqualTo(-1);
    }

    @Test
    void replayOnlineBeforeTimerStillRecovers() {
        // 换主重放：存档早于定时器触发，重放时上线事件先于 fireDue 被处理，内存里 open = false；
        // 原持有者已开过告警（键 OPENED:T0+5m 已在库里），重放必须照样恢复，否则告警永远开着
        disconnect(T0);
        connect(T0 + 8 * MIN);
        assertThat(effects.effectKeys()).containsExactly(recovered(T0 + 8 * MIN));
        verify(writer).recover(eq(recovered(T0 + 8 * MIN)), any(AlarmRule.class), eq(DEVICE_ID), eq(T0 + 8 * MIN),
                any(), any());
    }

    @Test
    void replayDataEvidenceBeforeTimerStillRecovers() {
        disconnect(T0);
        send(MessageType.PROPERTY, T0 + 7 * MIN, Map.of("oilTemp", 1.0));
        assertThat(effects.effectKeys()).containsExactly(recovered(T0 + 7 * MIN));
    }

    @Test
    void ruleEditWhileOfflineReschedulesWithNewN() {
        // 设备离线期间改了 N（离线设备收不到 onConfigChanged）：定时器按新 N 重新登记，不丢告警
        disconnect(T0);
        useRule(rule(2, true, 10));
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).isEmpty();
        assertThat(slot.timers()).hasSize(1);
        assertThat(slot.timers().get(0).fireAt()).isEqualTo(T0 + 10 * MIN);
        engine.fireDue(slot, T0 + 11 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 10 * MIN));
        assertThat(state().ruleVersion()).isEqualTo(2);
    }

    @Test
    void nonJudgmentRuleEditWhileOfflineStillOpens() {
        disconnect(T0);
        useRule(rule(2, true, 5));
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN));
    }

    @Test
    void deviceClockAheadStillHonorsDisconnect() {
        // 设备时钟比 EMQX 快 1 小时：上下线事件只与上下线事件比较先后，不与设备时间比较
        send(MessageType.PROPERTY, T0 + 60 * MIN, T0, Map.of("oilTemp", 1.0));
        disconnect(T0 + MIN);
        assertThat(slot.timers()).hasSize(1);
        engine.fireDue(slot, T0 + 7 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 6 * MIN));
    }

    @Test
    void staleDisconnectAfterConnectIgnored() {
        disconnect(T0);
        connect(T0 + MIN);
        // 晚到的、早于上一个上下线事件的下线事件不重新进入离线
        disconnect(T0 + 30_000);
        assertThat(slot.timers()).isEmpty();
        assertThat(state().offlineSince()).isEqualTo(-1);
    }

    @Test
    void timerSkipsDisabledDeviceOrTenant() {
        disconnect(T0);
        when(scopes.of(TENANT, "dk")).thenReturn(new DeviceScope(DEVICE_ID, 2, 3, ZoneId.of("Asia/Shanghai"),
                "DISABLED", "ACTIVE"));
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).isEmpty();
        assertThat(state()).isNull();

        setUp();
        disconnect(T0);
        when(scopes.of(TENANT, "dk")).thenReturn(new DeviceScope(DEVICE_ID, 2, 3, ZoneId.of("Asia/Shanghai"),
                "ENABLED", "DISABLED"));
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).isEmpty();
    }

    @Test
    void timerIgnoredWhenRuleDisabled() {
        disconnect(T0);
        useRule(rule(1, false));
        engine.fireDue(slot, T0 + 6 * MIN);
        assertThat(effects.effectKeys()).isEmpty();
        assertThat(state()).isNull();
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

    // ---- 接入来源 via（V0.4-D 合入，spec 第 14 节）：与 presence-apply.lua 同一规则 ----

    private static final String GW = "gateway:gw1";

    private void sendVia(MessageType type, long ts, String via, Map<String, Object> props) {
        seq++;
        engine.apply(slot, new DeviceEvent(seq + "-0", TENANT, "pk", "dk", type, ts, ts, props, false, via));
    }

    @Test
    void directOnlineChildIgnoresGatewayCascade() {
        // 子设备绑定在网关上、但此刻自己直连在线：网关掉线级联（via = gateway:gw1）不使它离线
        connect(T0);
        sendVia(MessageType.PRESENCE_DISCONNECTED, T0 + MIN, GW, Map.of());
        assertThat(slot.timers()).isEmpty();
        assertThat(state().offlineSince()).isEqualTo(-1);
        assertThat(state().via()).isEqualTo("direct");
        engine.fireDue(slot, T0 + 10 * MIN);
        assertThat(effects.effectKeys()).isEmpty();
    }

    @Test
    void childViaGatewayAlarmsAfterGatewayDropsForNAndRecoversOnLogin() {
        sendVia(MessageType.PRESENCE_CONNECTED, T0, GW, Map.of());
        assertThat(state().via()).isEqualTo(GW);
        // 网关掉线：server 为名下子设备写级联下线（via = 该网关）
        sendVia(MessageType.PRESENCE_DISCONNECTED, T0 + MIN, GW, Map.of());
        assertThat(slot.timers()).hasSize(1);
        engine.fireDue(slot, T0 + 7 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 6 * MIN));
        // 网关重连后重新 login 子设备：恢复
        sendVia(MessageType.PRESENCE_CONNECTED, T0 + 9 * MIN, GW, Map.of());
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 6 * MIN), recovered(T0 + 9 * MIN));
        assertThat(state().offlineSince()).isEqualTo(-1);
    }

    @Test
    void childSwitchingFromGatewayToDirect() {
        sendVia(MessageType.PRESENCE_CONNECTED, T0, GW, Map.of());
        // 子设备改为自己直连：EMQX 上线事件把来源改为 direct
        connect(T0 + MIN);
        // 之后网关的 logout / 掉线级联不再影响它
        sendVia(MessageType.PRESENCE_DISCONNECTED, T0 + 2 * MIN, GW, Map.of());
        assertThat(slot.timers()).isEmpty();
        // 直连断开才离线
        disconnect(T0 + 3 * MIN);
        assertThat(slot.timers()).hasSize(1);
        engine.fireDue(slot, T0 + 9 * MIN);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 8 * MIN));
    }

    @Test
    void childSwitchingFromDirectToGatewayIgnoresLaterDirectDisconnect() {
        connect(T0);
        sendVia(MessageType.PRESENCE_CONNECTED, T0 + MIN, GW, Map.of());
        // 设备不再直连后 EMQX 的断开事件（来源 direct）不使经网关在线的设备离线
        disconnect(T0 + 2 * MIN);
        assertThat(slot.timers()).isEmpty();
        assertThat(state().via()).isEqualTo(GW);
    }

    @Test
    void dataEvidenceTakesTheDataVia() {
        disconnect(T0);
        // 离线后经网关来了属性：按数据上线，来源改为该网关
        sendVia(MessageType.PROPERTY, T0 + MIN, GW, Map.of("oilTemp", 1.0));
        assertThat(slot.timers()).isEmpty();
        assertThat(state().via()).isEqualTo(GW);
        // 迟到的直连断开不影响；网关级联才离线
        disconnect(T0 + 2 * MIN);
        assertThat(slot.timers()).isEmpty();
        sendVia(MessageType.PRESENCE_DISCONNECTED, T0 + 3 * MIN, GW, Map.of());
        assertThat(slot.timers()).hasSize(1);
    }

    @Test
    void firstPropertyRecordsViaWhileOnlineDataKeepsIt() {
        // 规则建立时设备已经经网关在线（没见过上线事件）：第一条属性记下来源
        sendVia(MessageType.PROPERTY, T0, GW, Map.of("oilTemp", 1.0));
        assertThat(state().via()).isEqualTo(GW);
        assertThat(state().offlineSince()).isEqualTo(-1);
        // 在线时的数据不改来源（同 lua：已在线只刷新 lastSeen）
        send(MessageType.PROPERTY, T0 + MIN, Map.of("oilTemp", 1.0));
        assertThat(state().via()).isEqualTo(GW);
        disconnect(T0 + 2 * MIN);
        assertThat(slot.timers()).isEmpty();
    }

    @Test
    void directDisconnectWithoutAnyStateApplies() {
        // 没有状态（规则建立后没见过任何消息）：直连下线照常生效
        disconnect(T0);
        assertThat(slot.timers()).hasSize(1);
        assertThat(state().via()).isEqualTo("direct");
    }

    @Test
    void gatewayDisconnectWithoutAnyStateIgnored() {
        // 来源未知时的网关级联 / 解绑下线忽略：经网关在线的子设备每分钟有数据，状态早已记下 via；
        // 来源未知更可能是不发数据的直连设备，宁可漏一次告警也不误报
        sendVia(MessageType.PRESENCE_DISCONNECTED, T0, GW, Map.of());
        assertThat(slot.timers()).isEmpty();
        assertThat(state()).isNull();
        engine.fireDue(slot, T0 + 10 * MIN);
        assertThat(effects.effectKeys()).isEmpty();
    }

    @Test
    void stateEncodingRoundTrips() {
        OfflineState s = new OfflineState(TENANT, 3, T0, T0 + 1, true, GW);
        assertThat(s.encode()[0]).isEqualTo((byte) 3);
        assertThat(OfflineState.decode(s.encode())).isEqualTo(s);
        // 格式 2（V0.5-B，无 via）：来源按 direct
        byte[] v2 = java.nio.ByteBuffer.allocate(34).put((byte) 2).putLong(TENANT).putLong(3).putLong(T0)
                .putLong(T0 + 1).put((byte) 1).array();
        assertThat(OfflineState.decode(v2)).isEqualTo(new OfflineState(TENANT, 3, T0, T0 + 1, true, "direct"));
        // 格式 1（无「最后上下线事件时间」）：按离线起点补齐
        byte[] v1 = java.nio.ByteBuffer.allocate(26).put((byte) 1).putLong(TENANT).putLong(3).putLong(T0)
                .put((byte) 1).array();
        assertThat(OfflineState.decode(v1)).isEqualTo(new OfflineState(TENANT, 3, T0, T0, true, "direct"));
    }
}
