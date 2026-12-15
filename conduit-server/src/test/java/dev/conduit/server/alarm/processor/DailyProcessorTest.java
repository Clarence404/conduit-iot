package dev.conduit.server.alarm.processor;

import dev.conduit.common.message.MessageType;
import dev.conduit.server.alarm.AlarmEffects;
import dev.conduit.server.alarm.AlarmRule;
import dev.conduit.server.alarm.AlarmRuleCache;
import dev.conduit.server.alarm.AlarmWriter;
import dev.conduit.server.alarm.DeviceScope;
import dev.conduit.server.alarm.DeviceScopeCache;
import dev.conduit.server.alarm.RuleParams.DailyParams;
import dev.conduit.server.alarm.RuleParams.Direction;
import dev.conduit.server.alarm.RuleParams.Method;
import dev.conduit.server.alarm.RuleType;
import dev.conduit.server.alarm.Severity;
import dev.conduit.server.rules.runtime.DeviceEvent;
import dev.conduit.server.rules.runtime.InMemoryEffects;
import dev.conduit.server.rules.runtime.ProcessorRegistry;
import dev.conduit.server.rules.runtime.RuleRuntimeMetrics;
import dev.conduit.server.rules.runtime.SlotEngine;
import dev.conduit.server.rules.runtime.SlotState;
import dev.conduit.server.thingmodel.ThingModelCache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 按日累计处理器（V0.5-B spec 3.4、4.3）：经 {@link SlotEngine} + {@link InMemoryEffects} 驱动，规则缓存与设备映射是假的。
 * 规则 9：属性 eday，设备 dk（id 55），站点时区缺省 Asia/Shanghai。
 */
class DailyProcessorTest {

    private static final long TENANT = 1;
    private static final long RULE = 9;
    private static final long DEVICE_ID = 55;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private AlarmRuleCache rules;
    private AlarmWriter writer;
    private SimpleMeterRegistry registry;
    private DailyProcessor processor;
    private SlotEngine engine;
    private InMemoryEffects effects;
    private SlotState slot;
    private ZoneId zone;
    private DeviceScopeCache scopes;
    private int seq;

    /** 以给定规则参数与站点时区新建一套处理器与槽。 */
    private void setUp(Method method, Direction direction, double limit, ZoneId siteZone) {
        zone = siteZone;
        rules = mock(AlarmRuleCache.class);
        scopes = mock(DeviceScopeCache.class);
        writer = mock(AlarmWriter.class);
        ThingModelCache thingModels = mock(ThingModelCache.class);
        when(thingModels.find(anyString())).thenReturn(Optional.empty());
        when(scopes.of(TENANT, "dk")).thenReturn(new DeviceScope(DEVICE_ID, 2, 3, siteZone));
        registry = new SimpleMeterRegistry();
        processor = new DailyProcessor(new RuleProcessorSupport(rules, scopes), new AlarmEffects(writer),
                thingModels, new RuleRuntimeMetrics(registry));
        useRule(new DailyParams("eday", method, direction, limit), 1, true);
        effects = new InMemoryEffects();
        engine = new SlotEngine(new ProcessorRegistry(List.of(processor)), effects);
        slot = new SlotState(0);
        seq = 0;
    }

    /** 让规则缓存返回给定参数、版本与启用状态的规则 9。 */
    private void useRule(DailyParams params, long version, boolean enabled) {
        AlarmRule r = new AlarmRule(RULE, TENANT, 100, "pk", null, null, "日发电量", RuleType.DAILY,
                Severity.MAJOR, enabled, params, List.of(), version);
        when(rules.hasAny(TENANT, "pk", RuleType.DAILY)).thenReturn(true);
        when(rules.applicable(eq(TENANT), eq("pk"), any(), eq(RuleType.DAILY))).thenReturn(List.of(r));
        when(rules.get(TENANT, RULE)).thenReturn(Optional.of(r));
        when(rules.byId(RULE)).thenReturn(Optional.of(r));
    }

    private void setUp(Method method, Direction direction, double limit) {
        setUp(method, direction, limit, SHANGHAI);
    }

    /** 站点时区的本地时刻 → 毫秒。 */
    private long at(String local) {
        return LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli();
    }

    private void send(long ts, double value) {
        send(ts, ts, value);
    }

    private void send(long ts, long receivedAt, double value) {
        seq++;
        engine.apply(slot, new DeviceEvent(seq + "-0", TENANT, "pk", "dk", MessageType.PROPERTY, ts, receivedAt,
                Map.of("eday", value), false));
    }

    /** 规则生效的第一天只观测了一部分、不判定低于：先在前一天送一条达标数据作为预热。 */
    private void warmUp(String local, double value) {
        send(at(local), value);
    }

    private void fire(String local) {
        engine.fireDue(slot, at(local));
    }

    private static String opened(long at) {
        return "alarm:" + RULE + ":dk:OPENED:" + at;
    }

    private static String recovered(long at) {
        return "alarm:" + RULE + ":dk:RECOVERED:" + at;
    }

    private static String note(long at) {
        return "alarm:" + RULE + ":dk:NOTE:" + at;
    }

    private DailyState state() {
        SlotState.Entry e = slot.entry("dk", DailyProcessor.ID, Long.toString(RULE));
        return e == null ? null : (DailyState) e.state();
    }

    @Test
    void sumAddsDistinctTsOnly() {
        setUp(Method.SUM, Direction.ABOVE, 10);
        send(at("2026-12-01T10:00"), 6);
        send(at("2026-12-01T10:00"), 6); // 同一 ts 的重复只加一次
        assertThat(state().value()).isEqualTo(6);
        send(at("2026-12-01T10:01"), 3);
        assertThat(effects.effectKeys()).isEmpty();
        send(at("2026-12-01T10:02"), 2);
        assertThat(state().value()).isEqualTo(11);
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-01T10:02")));
    }

    @Test
    void subDevicePropertyViaGatewayAccumulatesLikeDirect() {
        // V0.4-D：经网关的子设备属性与直连同样累计
        setUp(Method.SUM, Direction.ABOVE, 10);
        for (String local : new String[]{"2026-12-01T10:00", "2026-12-01T10:01"}) {
            seq++;
            engine.apply(slot, new DeviceEvent(seq + "-0", TENANT, "pk", "dk", MessageType.PROPERTY, at(local),
                    at(local), Map.of("eday", 6.0), false, "gateway:gw1"));
        }
        assertThat(state().value()).isEqualTo(12);
        assertThat(effects.effectKeys()).hasSize(1);
    }

    @Test
    void deviceTotalTakesLatestTsValue() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        send(at("2026-12-01T10:00"), 30);
        send(at("2026-12-01T12:00"), 60);
        send(at("2026-12-01T11:00"), 20); // 更早的 ts，不改当日值
        assertThat(state().value()).isEqualTo(60);
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).isEmpty();

        send(at("2026-12-02T10:00"), 60);
        send(at("2026-12-02T12:00"), 40);
        fire("2026-12-03T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-03T00:00")));
    }

    @Test
    void aboveOpensImmediatelyAndRecoversAtMidnight() {
        setUp(Method.SUM, Direction.ABOVE, 10);
        send(at("2026-12-01T10:00"), 6);
        send(at("2026-12-01T11:00"), 6);
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-01T11:00")));
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-01T11:00")),
                recovered(at("2026-12-02T00:00")));
        // 第二天重新累计
        send(at("2026-12-02T10:00"), 6);
        assertThat(effects.effectKeys()).hasSize(2);
        send(at("2026-12-02T11:00"), 6);
        assertThat(effects.effectKeys()).last().isEqualTo(opened(at("2026-12-02T11:00")));
    }

    @Test
    void belowJudgedAtDayEndAndNotesEachFailingDay() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        assertThat(effects.effectKeys()).isEmpty();
        fire("2026-12-02T00:09"); // 宽限期内不判定
        assertThat(effects.effectKeys()).isEmpty();
        fire("2026-12-02T00:10");
        send(at("2026-12-02T10:00"), 30);
        fire("2026-12-03T00:10");
        send(at("2026-12-03T10:00"), 60);
        fire("2026-12-04T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-02T00:00")),
                note(at("2026-12-03T00:00")), recovered(at("2026-12-04T00:00")));
        verify(writer).note(eq(note(at("2026-12-03T00:00"))), eq(RULE), eq(DEVICE_ID),
                eq(at("2026-12-03T00:00")), eq("仍未达标（当日值 30）"));
    }

    @Test
    void dayWithoutDataCountsAsBelow() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        send(at("2026-12-01T10:00"), 60);
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).isEmpty();
        fire("2026-12-03T00:10"); // 12-02 一条数据都没有
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-03T00:00")));
    }

    @Test
    void lateDataForFinalizedDaySkipped() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        fire("2026-12-02T00:10");
        send(at("2026-12-01T23:00"), 100); // 12-01 已判定，晚到
        Counter late = registry.find("conduit.rules.runtime.skipped").tag("reason", "LATE_FOR_DAY").counter();
        assertThat(late).isNotNull();
        assertThat(late.count()).isEqualTo(1.0);
        fire("2026-12-03T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-02T00:00")),
                note(at("2026-12-03T00:00")));
    }

    @Test
    void newDayMessageFinalizesPreviousDayBeforeTimer() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        fire("2026-12-02T00:10");
        send(at("2026-12-02T08:00"), 70);
        fire("2026-12-03T00:10");
        List<String> timerFirst = new ArrayList<>(effects.effectKeys());

        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        send(at("2026-12-02T08:00"), 70); // 新一天的消息先于定时器到达
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-02T00:00")));
        fire("2026-12-02T00:10"); // 已判定过的一天不再重复
        fire("2026-12-03T00:10");
        assertThat(effects.effectKeys()).isEqualTo(timerFirst);
        assertThat(timerFirst).containsExactly(opened(at("2026-12-02T00:00")), recovered(at("2026-12-03T00:00")));
    }

    @Test
    void dayBoundaryFollowsSiteZoneAcrossDst() {
        // 美国东部 2026-03-08 凌晨 2 点进入夏令时，这一天只有 23 小时
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50, ZoneId.of("America/New_York"));
        long first = OffsetDateTime.parse("2026-03-08T00:30-05:00").toInstant().toEpochMilli();
        long nextDay = OffsetDateTime.parse("2026-03-09T00:30-04:00").toInstant().toEpochMilli();
        long midnight = OffsetDateTime.parse("2026-03-09T00:00-04:00").toInstant().toEpochMilli();
        send(OffsetDateTime.parse("2026-03-07T12:00-05:00").toInstant().toEpochMilli(), 60); // 预热
        send(first, 20);
        assertThat(slot.timers()).hasSize(1);
        assertThat(slot.timers().get(0).fireAt()).isEqualTo(midnight + 10 * 60_000L);
        // 距当天 0 点不到 24 小时（按固定 24 小时切日仍算同一天），但按站点时区已是次日
        send(nextDay, 60);
        assertThat(effects.effectKeys()).containsExactly(opened(midnight));
        assertThat(midnight - (first - 30 * 60_000L)).isEqualTo(23 * 3_600_000L);
    }

    @Test
    void replayYieldsSameEffectKeys() {
        setUp(Method.SUM, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        send(at("2026-12-01T11:00"), 10);
        fire("2026-12-02T00:10");
        send(at("2026-12-02T10:00"), 30);
        fire("2026-12-03T00:10");
        fire("2026-12-04T00:10"); // 12-03 无数据
        send(at("2026-12-04T10:00"), 40);
        send(at("2026-12-04T10:00"), 40); // 重复
        send(at("2026-12-04T11:00"), 20);
        fire("2026-12-05T00:10");
        List<String> live = new ArrayList<>(effects.effectKeys());
        assertThat(live).containsExactly(opened(at("2026-12-02T00:00")), note(at("2026-12-03T00:00")),
                note(at("2026-12-04T00:00")), recovered(at("2026-12-05T00:00")));

        // 重放：积压期间定时器不触发，换日全部由消息推动；中途从存档（编码 → 解码）恢复
        setUp(Method.SUM, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        send(at("2026-12-01T11:00"), 10);
        send(at("2026-12-02T10:00"), 30);
        DailyState restored = processor.decode(processor.encode(state()));
        slot.putEntry("dk", DailyProcessor.ID, Long.toString(RULE), new SlotState.Entry(restored, 1));
        send(at("2026-12-04T10:00"), 40);
        send(at("2026-12-04T10:00"), 40);
        send(at("2026-12-04T11:00"), 20);
        fire("2026-12-05T00:10");
        assertThat(effects.effectKeys()).isEqualTo(live);
    }

    @Test
    void firstPartialDayNotJudgedBelow() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        send(at("2026-12-01T10:00"), 20); // 规则生效的第一天只观测了一部分
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).isEmpty();
        fire("2026-12-03T00:10"); // 12-02 完整观测且无数据
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-03T00:00")));
    }

    @Test
    void configChangeDayNotJudgedBelow() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T08:00"), 20);
        useRule(new DailyParams("eday", Method.DEVICE_TOTAL, Direction.BELOW, 55), 2, true);
        send(at("2026-12-01T10:00"), 30); // 改了判定参数的当天：累计重置、当天不判定低于
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).isEmpty();
        send(at("2026-12-02T10:00"), 20);
        fire("2026-12-03T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-03T00:00")));
    }

    @Test
    void timerAppliesConfigChangeAndKeepsOpenAlarm() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-02T00:00")));
        // 12-02 期间改了判定参数且没有数据：定时器先看到新版本，自己应用配置变化（12-02 不判定），不丢状态
        useRule(new DailyParams("eday", Method.DEVICE_TOTAL, Direction.BELOW, 55), 2, true);
        fire("2026-12-03T00:10");
        assertThat(state()).isNotNull();
        assertThat(state().ruleVersion()).isEqualTo(2);
        assertThat(state().open()).isTrue();
        assertThat(slot.timers()).hasSize(1);
        send(at("2026-12-03T10:00"), 70); // 完整的一天达标
        fire("2026-12-04T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-02T00:00")),
                recovered(at("2026-12-04T00:00")));
    }

    @Test
    void nonJudgmentEditKeepsDailyTotal() {
        setUp(Method.SUM, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T08:00"), 20);
        // 只改名称、级别等（判定参数不变）：版本加一，当天累计保留、当天照常判定
        useRule(new DailyParams("eday", Method.SUM, Direction.BELOW, 50), 2, true);
        send(at("2026-12-01T10:00"), 10);
        assertThat(state().value()).isEqualTo(30);
        assertThat(state().partial()).isFalse();
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-02T00:00")));
        assertThat(state().ruleVersion()).isEqualTo(2);
    }

    @Test
    void nonJudgmentEditSeenFirstByTimerKeepsTotal() {
        setUp(Method.SUM, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T08:00"), 20);
        useRule(new DailyParams("eday", Method.SUM, Direction.BELOW, 50), 2, true);
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-02T00:00")));
    }

    @Test
    void timerSkipsDisabledDeviceOrTenant() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        when(scopes.of(TENANT, "dk")).thenReturn(new DeviceScope(DEVICE_ID, 2, 3, SHANGHAI, "RETIRED", "ACTIVE"));
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).isEmpty();
        assertThat(state()).isNull();

        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        send(at("2026-12-01T10:00"), 20);
        when(scopes.of(TENANT, "dk")).thenReturn(new DeviceScope(DEVICE_ID, 2, 3, SHANGHAI, "ENABLED", "DISABLED"));
        fire("2026-12-02T00:10");
        assertThat(effects.effectKeys()).isEmpty();
    }

    @Test
    void timerDropsStateWhenRuleDisabled() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        useRule(new DailyParams("eday", Method.DEVICE_TOTAL, Direction.BELOW, 50), 1, false);
        fire("2026-12-01T00:10");
        assertThat(state()).isNull();
        assertThat(effects.effectKeys()).isEmpty();
    }

    @Test
    void farFutureTsIgnored() {
        setUp(Method.DEVICE_TOTAL, Direction.BELOW, 50);
        warmUp("2026-11-30T10:00", 60);
        long now = at("2026-12-01T10:00");
        send(now, 20);
        send(now + 25 * 3_600_000L, now, 100); // 比接收时间超前 24 小时以上
        Counter future = registry.find("conduit.rules.runtime.skipped").tag("reason", "FUTURE_TS").counter();
        assertThat(future).isNotNull();
        assertThat(future.count()).isEqualTo(1.0);
        assertThat(state().day()).isEqualTo(java.time.LocalDate.parse("2026-12-01").toEpochDay());
        assertThat(state().value()).isEqualTo(20);
        send(now + 23 * 3_600_000L, now, 30); // 超前不到 24 小时照常（落在 12-02）
        assertThat(effects.effectKeys()).containsExactly(opened(at("2026-12-02T00:00")));
    }

    @Test
    void stateEncodingRoundTrips() {
        DailyState s = new DailyState(TENANT, 3, -77, 20_000, 12.5, true, 1_800_000_000_000L,
                new long[]{1_799_999_990_000L, 1_800_000_000_000L}, true, 19_999, true);
        assertThat(s.encode()[0]).isEqualTo((byte) 2);
        DailyState d = DailyState.decode(s.encode());
        assertThat(d).isEqualTo(s);
        DailyState empty = new DailyState(TENANT, 1, 5, 20_000, 0, false, Long.MIN_VALUE, new long[0], false, 19_999,
                false);
        assertThat(DailyState.decode(empty.encode())).isEqualTo(empty);
        // 格式 1 没有判定指纹（格式 2 把它追加在末尾）：读成 0（未知），其余字段不变
        DailyState unknown = new DailyState(TENANT, 1, 0, 20_000, 0, false, Long.MIN_VALUE, new long[0], false,
                19_999, false);
        byte[] v2 = unknown.encode();
        byte[] v1 = java.util.Arrays.copyOf(v2, v2.length - 1); // 指纹 0 编码为 1 个字节
        v1[0] = 1;
        assertThat(DailyState.decode(v1)).isEqualTo(unknown);
    }
}
