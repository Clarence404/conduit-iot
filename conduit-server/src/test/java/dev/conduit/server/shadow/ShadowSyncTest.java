package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.conduit.server.shadow.ShadowDtos.PropertyRow;
import dev.conduit.server.shadow.ShadowDtos.ShadowPendingReason;
import dev.conduit.server.shadow.ShadowDtos.ShadowPropertyState;
import dev.conduit.server.shadow.ShadowDtos.ShadowStatus;
import dev.conduit.server.shadow.ShadowDtos.ShadowView;
import dev.conduit.server.telemetry.LatestValue;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.PropertySpec;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link ShadowSync} 纯函数：每个属性状态、拒绝优先、DOUBLE 按小数位比较、不比较时间、整台设备原因顺序、无最新值权限隐藏。 */
class ShadowSyncTest {

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private static final PropertySpec VALVE = new PropertySpec("valve", "阀门", DataType.ENUM, null, null, null, null,
            Map.of(0L, "关闭", 1L, "开启"), true);
    private static final PropertySpec LIMIT = new PropertySpec("powerLimit", "有功限值", DataType.INT, "%", 0.0, 100.0,
            null, Map.of(), true);
    private static final PropertySpec THRESHOLD = new PropertySpec("alarmThreshold", "超温阈值", DataType.DOUBLE, "℃",
            60.0, 120.0, 1, Map.of(), true);
    private static final PropertySpec TEMP_RO = new PropertySpec("temp", "温度", DataType.DOUBLE, "℃", null, null, null,
            Map.of(), false);

    private static Map<String, PropertySpec> model(PropertySpec... specs) {
        Map<String, PropertySpec> m = new LinkedHashMap<>();
        for (PropertySpec s : specs) {
            m.put(s.identifier(), s);
        }
        return m;
    }

    private static DeviceShadow shadow(long version, long acked, Long rejected, Map<String, DesiredEntry> desired) {
        DeviceShadow s = new DeviceShadow();
        s.setDeviceId(1L);
        s.setTenantId(1L);
        s.setVersion(version);
        s.setAckedVersion(acked);
        s.setRejectedVersion(rejected);
        if (rejected != null) {
            s.setRejectCode(3);
            s.setRejectMessage("低于设备最小限值");
            s.setRejectProperty("powerLimit");
        }
        s.setSendAttempts(0);
        s.setDesired(desired);
        return s;
    }

    private static DesiredEntry entry(JsonNode value, long version) {
        return new DesiredEntry(value, 1000L, "admin", version);
    }

    private static PropertyRow row(ShadowView view, String id) {
        return view.properties().stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void notWritableWhenPropertyReadOnlyOrDeleted() {
        Map<String, DesiredEntry> d = new LinkedHashMap<>();
        d.put("temp", entry(F.numberNode(20.0), 1));
        d.put("gone", entry(F.numberNode(1), 1));
        ShadowView v = ShadowSync.evaluate(shadow(1, 1, null, d), model(TEMP_RO), Map.of(), true);
        assertThat(row(v, "temp").state()).isEqualTo(ShadowPropertyState.NOT_WRITABLE);
        assertThat(row(v, "temp").writable()).isFalse();
        assertThat(row(v, "gone").state()).isEqualTo(ShadowPropertyState.NOT_WRITABLE);
        assertThat(row(v, "gone").name()).isNull();
        assertThat(v.status()).isEqualTo(ShadowStatus.EMPTY);
    }

    @Test
    void syncedWhenAckedAndValueEqual() {
        ShadowView v = ShadowSync.evaluate(shadow(2, 2, null, Map.of("valve", entry(F.numberNode(0), 2))),
                model(VALVE), Map.of("valve", new LatestValue(0, 5L)), true);
        assertThat(row(v, "valve").state()).isEqualTo(ShadowPropertyState.SYNCED);
        assertThat(row(v, "valve").reason()).isNull();
        assertThat(row(v, "valve").reported()).isEqualTo(0);
        assertThat(row(v, "valve").reportedTs()).isEqualTo(5L);
        assertThat(v.status()).isEqualTo(ShadowStatus.SYNCED);
        assertThat(v.reason()).isNull();
    }

    @Test
    void pendingReasons() {
        Map<String, DesiredEntry> d = Map.of("valve", entry(F.numberNode(0), 3));
        assertThat(row(ShadowSync.evaluate(shadow(3, 2, null, d), model(VALVE), Map.of(), false), "valve").reason())
                .isEqualTo(ShadowPendingReason.DEVICE_OFFLINE);
        assertThat(row(ShadowSync.evaluate(shadow(3, 2, null, d), model(VALVE), Map.of(), true), "valve").reason())
                .isEqualTo(ShadowPendingReason.AWAITING_ACK);
        ShadowView mismatch = ShadowSync.evaluate(shadow(3, 3, null, d), model(VALVE),
                Map.of("valve", new LatestValue(1, 9L)), true);
        assertThat(row(mismatch, "valve").state()).isEqualTo(ShadowPropertyState.PENDING);
        assertThat(row(mismatch, "valve").reason()).isEqualTo(ShadowPendingReason.VALUE_MISMATCH);
        // 已确认但从未上报：同样是上报值与期望不符
        assertThat(row(ShadowSync.evaluate(shadow(3, 3, null, d), model(VALVE), Map.of(), true), "valve").reason())
                .isEqualTo(ShadowPendingReason.VALUE_MISMATCH);
    }

    @Test
    void rejectedWinsOverSynced() {
        // acked 4, 拒绝 6；powerLimit 在 v5 修改（落在被拒文档中且未被确认）→ REJECTED，即使上报值恰好相等
        // valve 在 v3 修改（≤ acked）→ 照常 SYNCED；alarmThreshold 在 v7 修改（> 拒绝版本）→ PENDING
        Map<String, DesiredEntry> d = new LinkedHashMap<>();
        d.put("valve", entry(F.numberNode(1), 3));
        d.put("powerLimit", entry(F.numberNode(5), 5));
        d.put("alarmThreshold", entry(F.numberNode(80.0), 7));
        ShadowView v = ShadowSync.evaluate(shadow(7, 4, 6L, d), model(VALVE, LIMIT, THRESHOLD),
                Map.of("valve", new LatestValue(1, 1L), "powerLimit", new LatestValue(5, 1L)), true);
        assertThat(row(v, "valve").state()).isEqualTo(ShadowPropertyState.SYNCED);
        assertThat(row(v, "powerLimit").state()).isEqualTo(ShadowPropertyState.REJECTED);
        assertThat(row(v, "alarmThreshold").state()).isEqualTo(ShadowPropertyState.PENDING);
        assertThat(v.status()).isEqualTo(ShadowStatus.REJECTED);
        assertThat(v.rejection().version()).isEqualTo(6L);
        assertThat(v.rejection().property()).isEqualTo("powerLimit");
        assertThat(v.rejection().code()).isEqualTo(3);
    }

    @Test
    void rejectionAtOrBelowAckedIsIgnored() {
        Map<String, DesiredEntry> d = Map.of("powerLimit", entry(F.numberNode(5), 5));
        ShadowView v = ShadowSync.evaluate(shadow(5, 5, 5L, d), model(LIMIT),
                Map.of("powerLimit", new LatestValue(5, 1L)), true);
        assertThat(row(v, "powerLimit").state()).isEqualTo(ShadowPropertyState.SYNCED);
    }

    @Test
    void doubleComparedAtDecimals() {
        ShadowView v = ShadowSync.evaluate(shadow(1, 1, null, Map.of("alarmThreshold", entry(F.numberNode(85.0), 1))),
                model(THRESHOLD), Map.of("alarmThreshold", new LatestValue(85.04, 1L)), true);
        assertThat(row(v, "alarmThreshold").state()).isEqualTo(ShadowPropertyState.SYNCED);
        ShadowView off = ShadowSync.evaluate(shadow(1, 1, null, Map.of("alarmThreshold", entry(F.numberNode(85.0), 1))),
                model(THRESHOLD), Map.of("alarmThreshold", new LatestValue(85.06, 1L)), true);
        assertThat(row(off, "alarmThreshold").state()).isEqualTo(ShadowPropertyState.PENDING);
        // 未配置小数位按 6 位；整数形式的上报值与 INT 期望值按数值比较
        PropertySpec noDecimals = new PropertySpec("x", "x", DataType.DOUBLE, null, null, null, null, Map.of(), true);
        ShadowView six = ShadowSync.evaluate(shadow(1, 1, null, Map.of("x", entry(F.numberNode(1.0000001), 1))),
                model(noDecimals), Map.of("x", new LatestValue(1, 1L)), true);
        assertThat(row(six, "x").state()).isEqualTo(ShadowPropertyState.SYNCED);
        ShadowView intVsLong = ShadowSync.evaluate(shadow(1, 1, null, Map.of("powerLimit", entry(F.numberNode(60L), 1))),
                model(LIMIT), Map.of("powerLimit", new LatestValue(60.0, 1L)), true);
        assertThat(row(intVsLong, "powerLimit").state()).isEqualTo(ShadowPropertyState.SYNCED);
    }

    @Test
    void boolAndTextExact() {
        PropertySpec b = new PropertySpec("on", "开关", DataType.BOOL, null, null, null, null, Map.of(), true);
        PropertySpec t = new PropertySpec("mode", "模式", DataType.TEXT, null, null, null, null, Map.of(), true);
        Map<String, DesiredEntry> d = new LinkedHashMap<>();
        d.put("on", entry(F.booleanNode(true), 1));
        d.put("mode", entry(F.textNode("eco"), 1));
        ShadowView v = ShadowSync.evaluate(shadow(1, 1, null, d), model(b, t),
                Map.of("on", new LatestValue(true, 1L), "mode", new LatestValue("ECO", 1L)), true);
        assertThat(row(v, "on").state()).isEqualTo(ShadowPropertyState.SYNCED);
        assertThat(row(v, "mode").state()).isEqualTo(ShadowPropertyState.PENDING);
    }

    @Test
    void noTimeComparison() {
        // 期望在 updatedAt = 1000 修改，上报 ts = 1（早得多）：已确认且值相等即为已同步
        ShadowView v = ShadowSync.evaluate(shadow(1, 1, null, Map.of("valve", entry(F.numberNode(1), 1))),
                model(VALVE), Map.of("valve", new LatestValue(1, 1L)), true);
        assertThat(row(v, "valve").state()).isEqualTo(ShadowPropertyState.SYNCED);
    }

    @Test
    void deviceLevelReasonOrder() {
        Map<String, DesiredEntry> d = new LinkedHashMap<>();
        d.put("valve", entry(F.numberNode(1), 1));          // acked → mismatch
        d.put("powerLimit", entry(F.numberNode(50), 2));    // 未确认
        ShadowView offline = ShadowSync.evaluate(shadow(2, 1, null, d), model(VALVE, LIMIT),
                Map.of("valve", new LatestValue(0, 1L)), false);
        assertThat(offline.status()).isEqualTo(ShadowStatus.PENDING);
        assertThat(offline.reason()).isEqualTo(ShadowPendingReason.DEVICE_OFFLINE);
        ShadowView online = ShadowSync.evaluate(shadow(2, 1, null, d), model(VALVE, LIMIT),
                Map.of("valve", new LatestValue(0, 1L)), true);
        assertThat(online.reason()).isEqualTo(ShadowPendingReason.AWAITING_ACK);
        ShadowView acked = ShadowSync.evaluate(shadow(2, 2, null, d), model(VALVE, LIMIT),
                Map.of("valve", new LatestValue(0, 1L), "powerLimit", new LatestValue(50, 1L)), true);
        assertThat(acked.reason()).isEqualTo(ShadowPendingReason.VALUE_MISMATCH);
        // 不可写的行不参与整台设备状态
        Map<String, DesiredEntry> withRo = new HashMap<>(d);
        withRo.put("temp", entry(F.numberNode(1.0), 2));
        ShadowView ok = ShadowSync.evaluate(shadow(2, 2, null, withRo), model(VALVE, LIMIT, TEMP_RO),
                Map.of("valve", new LatestValue(1, 1L), "powerLimit", new LatestValue(50, 1L)), true);
        assertThat(ok.status()).isEqualTo(ShadowStatus.SYNCED);
    }

    @Test
    void nullLatestHidesStates() {
        ShadowView v = ShadowSync.evaluate(shadow(1, 1, null, Map.of("valve", entry(F.numberNode(1), 1))),
                model(VALVE), null, true);
        assertThat(v.reportedVisible()).isFalse();
        assertThat(v.status()).isNull();
        assertThat(v.reason()).isNull();
        PropertyRow r = row(v, "valve");
        assertThat(r.state()).isNull();
        assertThat(r.reason()).isNull();
        assertThat(r.reported()).isNull();
        assertThat(r.reportedTs()).isNull();
        assertThat(r.desired()).isEqualTo(F.numberNode(1));
    }

    @Test
    void emptyShadowAndAvailableList() {
        ShadowView v = ShadowSync.evaluate(null, model(VALVE, LIMIT, TEMP_RO), Map.of(), true);
        assertThat(v.version()).isZero();
        assertThat(v.ackedVersion()).isZero();
        assertThat(v.properties()).isEmpty();
        assertThat(v.status()).isEqualTo(ShadowStatus.EMPTY);
        assertThat(v.available()).extracting(ShadowDtos.PropertyDef::id).containsExactly("valve", "powerLimit");
        ShadowView partly = ShadowSync.evaluate(shadow(1, 0, null, Map.of("valve", entry(F.numberNode(1), 1))),
                model(VALVE, LIMIT), Map.of(), true);
        assertThat(partly.available()).extracting(ShadowDtos.PropertyDef::id).containsExactly("powerLimit");
        assertThat(row(partly, "valve").enumItems()).hasSize(2);
    }

    @Test
    void rowsFollowModelOrderWithDeletedLast() {
        Map<String, DesiredEntry> d = new LinkedHashMap<>();
        d.put("gone", entry(F.numberNode(1), 1));
        d.put("powerLimit", entry(F.numberNode(1), 1));
        d.put("valve", entry(F.numberNode(1), 1));
        ShadowView v = ShadowSync.evaluate(shadow(1, 0, null, d), model(VALVE, LIMIT), Map.of(), true);
        assertThat(v.properties()).extracting(PropertyRow::id).containsExactly("valve", "powerLimit", "gone");
    }
}
