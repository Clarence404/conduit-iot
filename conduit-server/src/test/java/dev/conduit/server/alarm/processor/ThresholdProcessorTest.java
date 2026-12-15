package dev.conduit.server.alarm.processor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.IntNode;
import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.AlarmEffects;
import dev.conduit.server.alarm.AlarmRule;
import dev.conduit.server.alarm.AlarmRuleCache;
import dev.conduit.server.alarm.AlarmWriter;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.alarm.RuleParams.Comparator;
import dev.conduit.server.alarm.RuleParams.ThresholdParams;
import dev.conduit.server.alarm.RuleType;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.InMemoryEffects;
import dev.conduit.server.rules.runtime.ProcessorRegistry;
import dev.conduit.server.rules.runtime.SlotEngine;
import dev.conduit.server.rules.runtime.SlotState;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProfile;
import dev.conduit.server.thingmodel.PropertySpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 阈值持续处理器（V0.5-B spec 3.2、4.3）：经 {@link SlotEngine} + {@link InMemoryEffects} 驱动，规则缓存、设备映射与
 * 物模型都是假的。规则 7：{@code oilTemp > 90} 持续 3 分钟，设备 dk（id 55）。
 */
class ThresholdProcessorTest {

    private static final long TENANT = 1;
    private static final long RULE = 7;
    private static final long DEVICE_ID = 55;
    private static final long T0 = 1_800_000_000_000L;
    private static final long MIN = 60_000L;

    private AlarmRuleCache rules;
    private DeviceScopeCache scopes;
    private AlarmWriter writer;
    private ThresholdProcessor processor;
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
        var thingModels = mock(dev.conduit.server.thingmodel.ThingModelCache.class);
        when(thingModels.find("pk")).thenReturn(Optional.of(new ProductProfile("standard-json", Map.of(
                "oilTemp", new PropertySpec("oilTemp", "绕组温度", DataType.DOUBLE, "℃", null, null, 1, Map.of()),
                "alarm", new PropertySpec("alarm", "故障", DataType.BOOL, null, null, null, null, Map.of())))));
        processor = new ThresholdProcessor(new RuleProcessorSupport(rules, scopes), new AlarmEffects(writer),
                thingModels);
        useRule(rule(1, "oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 0));
        newRun();
    }

    private static AlarmRule rule(long version, String property, Comparator op, JsonNode value, int n, int m) {
        return rule(version, "油温过高", property, op, value, n, m);
    }

    private static AlarmRule rule(long version, String name, String property, Comparator op, JsonNode value, int n,
                                  int m) {
        return new AlarmRule(RULE, TENANT, 100, "pk", null, null, name, RuleType.THRESHOLD, Severity.CRITICAL,
                true, new ThresholdParams(property, op, value, n, m), List.of(), version);
    }

    /** 让假缓存返回该规则（模拟规则缓存重载到新版本）。 */
    private void useRule(AlarmRule r) {
        when(rules.hasAny(TENANT, "pk", RuleType.THRESHOLD)).thenReturn(true);
        when(rules.applicable(eq(TENANT), eq("pk"), any(), eq(RuleType.THRESHOLD))).thenReturn(List.of(r));
        when(rules.get(TENANT, RULE)).thenReturn(Optional.of(r));
        when(rules.byId(RULE)).thenReturn(Optional.of(r));
    }

    /** 全新的槽与效果记录（模拟在新状态上重放）。 */
    private void newRun() {
        effects = new InMemoryEffects();
        engine = new SlotEngine(new ProcessorRegistry(List.of(processor)), effects);
        slot = new SlotState(0);
        seq = 0;
    }

    private void send(long ts, Map<String, Object> props) {
        seq++;
        engine.apply(slot, new DeviceEvent(seq + "-0", TENANT, "pk", "dk", MessageType.PROPERTY, ts, ts, props,
                false));
    }

    private void temp(long ts, double v) {
        send(ts, Map.of("oilTemp", v));
    }

    private static String opened(long at) {
        return "alarm:" + RULE + ":dk:OPENED:" + at;
    }

    private static String recovered(long at) {
        return "alarm:" + RULE + ":dk:RECOVERED:" + at;
    }

    @Test
    void opensAfterDurationProvedByData() {
        temp(T0, 91);
        temp(T0 + 2 * MIN, 92);
        assertThat(effects.effectKeys()).isEmpty();
        temp(T0 + 3 * MIN, 93);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 3 * MIN));
        verify(writer).open(eq(opened(T0 + 3 * MIN)), any(AlarmRule.class), eq(DEVICE_ID), eq(T0 + 3 * MIN),
                eq("93"), contains("绕组温度 93 ℃ > 90 ℃ 持续 3 分钟"));
        // 告警开着时继续满足不再开
        temp(T0 + 4 * MIN, 94);
        assertThat(effects.effectKeys()).hasSize(1);
    }

    @Test
    void subDevicePropertyViaGatewayBehavesLikeDirect() {
        // V0.4-D：经网关的子设备属性（via = gateway:*，deviceKey / productKey 已是子设备身份）与直连同样判定
        for (long t : new long[]{T0, T0 + 2 * MIN, T0 + 3 * MIN}) {
            seq++;
            engine.apply(slot, new DeviceEvent(seq + "-0", TENANT, "pk", "dk", MessageType.PROPERTY, t, t,
                    Map.of("oilTemp", 93.0), false, "gateway:gw1"));
        }
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 3 * MIN));
    }

    @Test
    void zeroDurationOpensOnFirstMatch() {
        useRule(rule(1, "oilTemp", Comparator.GT, IntNode.valueOf(90), 0, 0));
        temp(T0, 90);
        assertThat(effects.effectKeys()).isEmpty();
        temp(T0 + MIN, 90.5);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + MIN));
    }

    @Test
    void missingPropertyKeepsTimer() {
        temp(T0, 91);
        send(T0 + MIN, Map.of("other", 1.0));
        send(T0 + 2 * MIN, Map.of());
        temp(T0 + 3 * MIN, 92);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 3 * MIN));
    }

    @Test
    void belowThresholdResetsStart() {
        temp(T0, 91);
        temp(T0 + MIN, 85);
        temp(T0 + 2 * MIN, 92);
        temp(T0 + 4 * MIN, 93);
        assertThat(effects.effectKeys()).isEmpty();
        temp(T0 + 5 * MIN, 94);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN));
    }

    @Test
    void recoverAfterMMinutes() {
        useRule(rule(1, "oilTemp", Comparator.GT, IntNode.valueOf(90), 0, 2));
        temp(T0, 91);
        temp(T0 + MIN, 80);
        temp(T0 + 2 * MIN, 80);
        assertThat(effects.effectKeys()).containsExactly(opened(T0));
        // 中间一条满足的数据清除「不满足」起点
        temp(T0 + 2 * MIN + 1, 95);
        temp(T0 + 3 * MIN, 80);
        temp(T0 + 4 * MIN, 80);
        assertThat(effects.effectKeys()).containsExactly(opened(T0));
        temp(T0 + 5 * MIN, 79);
        assertThat(effects.effectKeys()).containsExactly(opened(T0), recovered(T0 + 5 * MIN));
        verify(writer).recover(eq(recovered(T0 + 5 * MIN)), any(AlarmRule.class), eq(DEVICE_ID), eq(T0 + 5 * MIN),
                eq("79"), anyString());
    }

    @Test
    void outOfOrderIgnored() {
        temp(T0 + MIN, 91);
        // 乱序的不满足数据不得清除起点
        temp(T0, 80);
        temp(T0 + 4 * MIN, 92);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 4 * MIN));
        // 告警开着时乱序的不满足数据不得恢复（M = 0，若被处理就会立即恢复）
        temp(T0 + 2 * MIN, 50);
        assertThat(effects.effectKeys()).hasSize(1);
    }

    private List<String> runSequence() {
        temp(T0, 91);
        temp(T0 + 3 * MIN, 92);
        send(T0 + 4 * MIN, Map.of("x", 1.0));
        temp(T0 + 5 * MIN, 85);
        temp(T0 + 6 * MIN, 99);
        temp(T0 + 9 * MIN, 99);
        return new ArrayList<>(effects.effectKeys());
    }

    @Test
    void replayYieldsSameEffectKeys() {
        List<String> first = runSequence();
        newRun();
        List<String> second = runSequence();
        assertThat(first).containsExactly(opened(T0 + 3 * MIN), recovered(T0 + 5 * MIN), opened(T0 + 9 * MIN));
        assertThat(second).isEqualTo(first);
    }

    @Test
    void configChangeKeepsOpenAlarmAndUsesNewThreshold() {
        temp(T0, 91);
        temp(T0 + 3 * MIN, 93);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 3 * MIN));

        useRule(rule(2, "oilTemp", Comparator.GT, IntNode.valueOf(95), 3, 0));
        temp(T0 + 4 * MIN, 93);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 3 * MIN), recovered(T0 + 4 * MIN));

        temp(T0 + 5 * MIN, 96);
        temp(T0 + 7 * MIN, 96);
        assertThat(effects.effectKeys()).hasSize(2);
        temp(T0 + 8 * MIN, 96);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 3 * MIN), recovered(T0 + 4 * MIN),
                opened(T0 + 8 * MIN));
    }

    @Test
    void configChangeWhileSatisfyingRestartsDuration() {
        temp(T0, 91);
        // 判定参数变了（阈值 90 → 89）：起点清空
        useRule(rule(2, "oilTemp", Comparator.GT, IntNode.valueOf(89), 3, 0));
        // 起点清空：这条重新起算，T0 + 3m 不开
        temp(T0 + 2 * MIN, 92);
        temp(T0 + 3 * MIN, 93);
        assertThat(effects.effectKeys()).isEmpty();
        temp(T0 + 5 * MIN, 93);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 5 * MIN));
    }

    @Test
    void nonJudgmentEditKeepsDuration() {
        temp(T0, 91);
        // 只改名称、级别等非判定字段：版本加一但不重新计时，告警按原起点开启，告警行用新名称
        useRule(rule(2, "绕组温度过高", "oilTemp", Comparator.GT, IntNode.valueOf(90), 3, 0));
        temp(T0 + 2 * MIN, 92);
        temp(T0 + 3 * MIN, 93);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 3 * MIN));
        verify(writer).open(eq(opened(T0 + 3 * MIN)), argThat(r -> r.name().equals("绕组温度过高")), eq(DEVICE_ID),
                eq(T0 + 3 * MIN), eq("93"), anyString());
    }

    @Test
    void backfillAfterReconnectIsEvaluated() {
        // 断网期间缓存的数据在重连之后补传：设备时间早于上线事件（EMQX 时间），但比本规则见过的属性数据新，照常判定
        temp(T0, 80);
        engine.apply(slot, new DeviceEvent("p-1", TENANT, "pk", "dk", MessageType.PRESENCE_CONNECTED, T0 + 10 * MIN,
                T0 + 10 * MIN, Map.of(), false));
        temp(T0 + MIN, 91);
        temp(T0 + 2 * MIN, 92);
        temp(T0 + 4 * MIN, 94);
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 4 * MIN));
    }

    @Test
    void boolEqualsComparesBoolean() {
        useRule(rule(1, "alarm", Comparator.EQ, BooleanNode.TRUE, 0, 0));
        send(T0, Map.of("alarm", false));
        // 数值 1 不是布尔 true：按缺测处理
        send(T0 + MIN, Map.of("alarm", 1L));
        assertThat(effects.effectKeys()).isEmpty();
        send(T0 + 2 * MIN, Map.of("alarm", true));
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 2 * MIN));
        send(T0 + 3 * MIN, Map.of("alarm", false));
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + 2 * MIN), recovered(T0 + 3 * MIN));
        verify(writer).open(anyString(), any(AlarmRule.class), anyLong(), anyLong(), eq("true"), anyString());
    }

    @Test
    void notEqualsOnEnum() {
        useRule(rule(1, "mode", Comparator.NE, IntNode.valueOf(2), 0, 0));
        send(T0, Map.of("mode", 2L));
        assertThat(effects.effectKeys()).isEmpty();
        send(T0 + MIN, Map.of("mode", 3L));
        assertThat(effects.effectKeys()).containsExactly(opened(T0 + MIN));
    }

    @Test
    void instanceKeysAreRuleIdsAndConfigVersionIsRuleVersion() {
        DeviceEvent e = new DeviceEvent("1-0", TENANT, "pk", "dk", MessageType.PROPERTY, T0, T0, Map.of(), false);
        assertThat(processor.id()).isEqualTo("rule.threshold");
        assertThat(processor.instanceKeys(e)).containsExactly("7");
        assertThat(processor.configVersion("7")).isEqualTo(1);
        when(rules.byId(8)).thenReturn(Optional.empty());
        assertThat(processor.configVersion("8")).isEqualTo(-1);
    }

    @Test
    void instanceKeysSkipScopeLookupWhenProductHasNoRules() {
        DeviceEvent e = new DeviceEvent("1-0", TENANT, "pk2", "other", MessageType.PROPERTY, T0, T0, Map.of(), false);
        when(rules.hasAny(TENANT, "pk2", RuleType.THRESHOLD)).thenReturn(false);
        assertThat(processor.instanceKeys(e)).isEmpty();
        verify(scopes, never()).of(anyLong(), eq("other"));
    }

    @Test
    void instanceKeysEmptyForDeletedDeviceAndThrowOnFailure() {
        DeviceEvent gone = new DeviceEvent("1-0", TENANT, "pk", "gone", MessageType.PROPERTY, T0, T0, Map.of(), false);
        when(scopes.of(TENANT, "gone")).thenReturn(null);
        assertThat(processor.instanceKeys(gone)).isEmpty();

        DeviceEvent e = new DeviceEvent("1-0", TENANT, "pk", "dk", MessageType.PROPERTY, T0, T0, Map.of(), false);
        when(rules.applicable(eq(TENANT), eq("pk"), any(), eq(RuleType.THRESHOLD)))
                .thenThrow(new DataAccessResourceFailureException("not loaded"));
        assertThatThrownBy(() -> processor.instanceKeys(e)).isInstanceOf(DataAccessResourceFailureException.class);
    }

    @Test
    void stateRoundTripsWithFormatVersion() {
        ThresholdState s = new ThresholdState(TENANT, 3, 42, T0, -1, T0 + 5, true);
        byte[] bytes = processor.encode(s);
        assertThat(bytes[0]).isEqualTo((byte) 2);
        assertThat(processor.decode(bytes)).isEqualTo(s);
        // 格式 1：没有判定指纹（0 = 未知，下次改规则按判定参数已变处理）与属性数据最大 ts（不限制）
        byte[] v1 = java.nio.ByteBuffer.allocate(34).put((byte) 1).putLong(TENANT).putLong(3).putLong(T0)
                .putLong(-1).put((byte) 1).array();
        assertThat(processor.decode(v1)).isEqualTo(new ThresholdState(TENANT, 3, 0, T0, -1, Long.MIN_VALUE, true));
        assertThatThrownBy(() -> processor.decode(new byte[]{9, 0})).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sideEffectRunsWithTenantBound() {
        useRule(rule(1, "oilTemp", Comparator.GT, IntNode.valueOf(90), 0, 0));
        Long[] bound = new Long[1];
        org.mockito.Mockito.doAnswer(inv -> {
            bound[0] = dev.conduit.server.tenant.TenantContext.get();
            return null;
        }).when(writer).open(anyString(), any(), anyLong(), anyLong(), anyString(), anyString());
        temp(T0, 91);
        assertThat(bound[0]).isEqualTo(TENANT);
        assertThat(dev.conduit.server.tenant.TenantContext.get()).isNull();
        verify(writer, never()).recover(anyString(), any(), anyLong(), anyLong(), anyString(), anyString());
    }
}
