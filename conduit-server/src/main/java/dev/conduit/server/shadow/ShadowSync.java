package dev.conduit.server.shadow;

import com.fasterxml.jackson.databind.JsonNode;
import dev.conduit.server.shadow.ShadowDtos.PropertyDef;
import dev.conduit.server.shadow.ShadowDtos.PropertyRow;
import dev.conduit.server.shadow.ShadowDtos.Rejection;
import dev.conduit.server.shadow.ShadowDtos.ShadowPendingReason;
import dev.conduit.server.shadow.ShadowDtos.ShadowPropertyState;
import dev.conduit.server.shadow.ShadowDtos.ShadowStatus;
import dev.conduit.server.shadow.ShadowDtos.ShadowView;
import dev.conduit.server.telemetry.LatestValue;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.EnumItem;
import dev.conduit.server.thingmodel.PropertySpec;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 影子同步状态计算（V0.4-A2 spec 5.3），纯函数、无副作用：由影子行、当前物模型、最新上报值与在线状态得出视图。
 * <p>每个期望属性自上而下取第一个满足的状态：NOT_WRITABLE → REJECTED → SYNCED → PENDING。
 * <b>不比较时间</b>：上报时间来自设备时钟，与服务器时钟不可比；已确认且上报值等于期望值即为已同步。
 * <p>相等：BOOL / TEXT 精确相等；INT / ENUM 按数值相等；DOUBLE 两边按物模型小数位（缺省 6 位）HALF_UP 舍入后相等。
 */
public final class ShadowSync {

    /** DOUBLE 未配置小数位时的比较精度。 */
    static final int DEFAULT_DECIMALS = 6;

    private ShadowSync() {
    }

    /**
     * 计算影子视图。
     *
     * @param shadow 影子行；null 表示设备从未设过期望值（视为 version 0 的空影子）
     * @param model  产品当前物模型属性（标识 → 定义，按物模型顺序）；产品无物模型时传空 Map
     * @param latest 设备最新值（测点标识 → 值）；<b>null 表示当前用户没有读最新值权限</b>，
     *               此时各行的上报值、状态与整台设备状态均为 null，避免借影子接口绕过最新值权限
     * @param online 设备当前是否在线（决定未确认时的原因是「设备离线」还是「等待设备确认」）
     * @return 视图；{@code dispatch} 为 null
     */
    public static ShadowView evaluate(DeviceShadow shadow, Map<String, PropertySpec> model,
                                      Map<String, LatestValue> latest, boolean online) {
        long version = shadow == null ? 0 : nz(shadow.getVersion());
        long acked = shadow == null ? 0 : nz(shadow.getAckedVersion());
        Long rejected = shadow == null ? null : shadow.getRejectedVersion();
        // 只有严格高于已确认版本的拒绝才有效（spec 5.3）；更低的拒绝已被确认覆盖
        Long activeReject = rejected != null && rejected > acked ? rejected : null;
        Map<String, DesiredEntry> desired = shadow == null || shadow.getDesired() == null
                ? Map.of() : shadow.getDesired();
        boolean visible = latest != null;

        List<PropertyRow> rows = new ArrayList<>();
        List<PropertyDef> available = new ArrayList<>();
        // 物模型顺序在前
        for (PropertySpec spec : model.values()) {
            DesiredEntry e = desired.get(spec.identifier());
            if (e != null) {
                rows.add(row(spec.identifier(), spec, e, acked, activeReject, latest, online));
            } else if (spec.writable()) {
                available.add(def(spec));
            }
        }
        // 已从物模型删除的属性排在最后
        desired.forEach((id, e) -> {
            if (!model.containsKey(id)) {
                rows.add(row(id, null, e, acked, activeReject, latest, online));
            }
        });

        ShadowStatus status = null;
        ShadowPendingReason reason = null;
        if (visible) {
            status = deviceStatus(rows);
            reason = status == ShadowStatus.PENDING ? deviceReason(rows) : null;
        }
        Rejection rejection = activeReject == null ? null : new Rejection(activeReject,
                shadow.getRejectCode() == null ? 0 : shadow.getRejectCode(), shadow.getRejectMessage(),
                shadow.getRejectProperty(), instant(shadow.getRejectedAt()));
        return new ShadowView(version, acked, shadow == null ? null : instant(shadow.getAckedAt()), rejection,
                shadow == null ? null : shadow.getLastSentVersion(),
                shadow == null ? null : instant(shadow.getLastSentAt()),
                shadow == null || shadow.getSendAttempts() == null ? 0 : shadow.getSendAttempts(),
                online, visible, status, reason, List.copyOf(rows), List.copyOf(available), null);
    }

    /**
     * 判断最新上报值是否等于期望值（规则见类注释）。spec 为 null（属性已删除）时按 JSON 值原样比较。
     *
     * @param reported 最新上报值（Redis 反序列化得到的 Number / Boolean / String），null 表示未上报
     */
    static boolean valueEquals(PropertySpec spec, JsonNode desired, Object reported) {
        if (reported == null || desired == null || desired.isNull()) {
            return false;
        }
        DataType type = spec == null ? null : spec.dataType();
        if (type == DataType.BOOL) {
            return desired.isBoolean() && reported instanceof Boolean b && b == desired.booleanValue();
        }
        if (type == DataType.TEXT) {
            return desired.isTextual() && reported instanceof String s && s.equals(desired.textValue());
        }
        if (type == DataType.INT || type == DataType.ENUM || type == DataType.DOUBLE) {
            if (!desired.isNumber() || !(reported instanceof Number n)) {
                return false;
            }
            BigDecimal a = decimal(desired.numberValue());
            BigDecimal b = decimal(n);
            if (a == null || b == null) {
                return false;
            }
            if (type == DataType.DOUBLE) {
                int scale = spec.decimals() == null ? DEFAULT_DECIMALS : spec.decimals();
                a = a.setScale(scale, RoundingMode.HALF_UP);
                b = b.setScale(scale, RoundingMode.HALF_UP);
            }
            return a.compareTo(b) == 0;
        }
        // 无类型信息：数值按数值比较，其余按 JSON 文本比较
        if (desired.isNumber() && reported instanceof Number n) {
            BigDecimal a = decimal(desired.numberValue());
            BigDecimal b = decimal(n);
            return a != null && b != null && a.compareTo(b) == 0;
        }
        if (desired.isBoolean()) {
            return reported instanceof Boolean b && b == desired.booleanValue();
        }
        return desired.isTextual() && desired.textValue().equals(reported);
    }

    private static PropertyRow row(String id, PropertySpec spec, DesiredEntry e, long acked, Long activeReject,
                                   Map<String, LatestValue> latest, boolean online) {
        boolean writable = spec != null && spec.writable();
        LatestValue reported = latest == null ? null : latest.get(id);
        ShadowPropertyState state = null;
        ShadowPendingReason reason = null;
        if (latest != null) {
            long v = e.version();
            if (!writable) {
                state = ShadowPropertyState.NOT_WRITABLE;
            } else if (activeReject != null && v <= activeReject && v > acked) {
                state = ShadowPropertyState.REJECTED;
            } else if (acked >= v && reported != null && valueEquals(spec, e.value(), reported.value())) {
                state = ShadowPropertyState.SYNCED;
            } else {
                state = ShadowPropertyState.PENDING;
                reason = acked < v
                        ? (online ? ShadowPendingReason.AWAITING_ACK : ShadowPendingReason.DEVICE_OFFLINE)
                        : ShadowPendingReason.VALUE_MISMATCH;
            }
        }
        PropertyDef d = spec == null ? null : def(spec);
        return new PropertyRow(id, d == null ? null : d.name(), d == null ? null : d.type(),
                d == null ? null : d.unit(), d == null ? null : d.min(), d == null ? null : d.max(),
                d == null ? null : d.decimals(), d == null ? List.of() : d.enumItems(), writable, e.value(),
                e.version(), e.updatedAt(), e.updatedBy(), reported == null ? null : reported.value(),
                reported == null ? null : reported.ts(), state, reason);
    }

    /** 整台设备：忽略不可写的行；无行为 EMPTY；有拒绝为 REJECTED；全部已同步为 SYNCED；否则 PENDING。 */
    private static ShadowStatus deviceStatus(List<PropertyRow> rows) {
        boolean any = false;
        boolean pending = false;
        for (PropertyRow r : rows) {
            if (r.state() == ShadowPropertyState.NOT_WRITABLE) {
                continue;
            }
            any = true;
            if (r.state() == ShadowPropertyState.REJECTED) {
                return ShadowStatus.REJECTED;
            }
            if (r.state() == ShadowPropertyState.PENDING) {
                pending = true;
            }
        }
        if (!any) {
            return ShadowStatus.EMPTY;
        }
        return pending ? ShadowStatus.PENDING : ShadowStatus.SYNCED;
    }

    /** 待同步原因取最靠前的一条：设备离线 → 等待设备确认 → 上报值与期望不符（按枚举声明顺序）。 */
    private static ShadowPendingReason deviceReason(List<PropertyRow> rows) {
        ShadowPendingReason best = null;
        for (PropertyRow r : rows) {
            if (r.reason() != null && (best == null || r.reason().ordinal() < best.ordinal())) {
                best = r.reason();
            }
        }
        return best;
    }

    private static PropertyDef def(PropertySpec spec) {
        List<EnumItem> items = new ArrayList<>();
        if (spec.enumLabels() != null) {
            spec.enumLabels().forEach((value, label) -> items.add(new EnumItem(value, label)));
        }
        return new PropertyDef(spec.identifier(), spec.name(), spec.dataType(), spec.unit(), spec.minValue(),
                spec.maxValue(), spec.decimals(), List.copyOf(items));
    }

    /** 有限数值转 BigDecimal；NaN / 无穷返回 null。 */
    private static BigDecimal decimal(Number n) {
        if (n instanceof BigDecimal b) {
            return b;
        }
        if (n instanceof Double || n instanceof Float) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? BigDecimal.valueOf(d) : null;
        }
        if (n instanceof java.math.BigInteger bi) {
            return new BigDecimal(bi);
        }
        return BigDecimal.valueOf(n.longValue());
    }

    private static long nz(Long v) {
        return v == null ? 0 : v;
    }

    private static Instant instant(OffsetDateTime t) {
        return t == null ? null : t.toInstant();
    }
}
