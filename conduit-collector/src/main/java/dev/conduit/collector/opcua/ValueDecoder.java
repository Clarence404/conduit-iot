package dev.conduit.collector.opcua;

import dev.conduit.collector.config.OpcUaConfig.Node;
import dev.conduit.collector.poll.ReadError;
import org.eclipse.milo.opcua.stack.core.StatusCodes;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;

import java.math.BigDecimal;

/** 把 OPC UA 的读数换算成测点的值（V1.1-C，纯函数）。只收质量为「好」的值：坏质量往往带着故障前的旧值。 */
final class ValueDecoder {

    /**
     * 换算结果。
     *
     * @param raw   没有乘倍率的原始值，取不出为 null
     * @param value 上报的值；没有有效读数为 null
     * @param error 读不了的原因；浮点数为 NaN 时值与原因都为 null，与 Modbus 相同
     */
    record Decoded(Object raw, Object value, ReadError error) {
    }

    private ValueDecoder() {
    }

    static Decoded decode(Node point, DataValue data) {
        StatusCode status = data.getStatusCode();
        Object raw = plain(data.getValue() == null ? null : data.getValue().getValue());
        ReadError error = reason(status);
        if (error != null) {
            return new Decoded(raw, null, error);
        }
        if (raw == null) {
            boolean notANumber = data.getValue() != null && data.getValue().getValue() instanceof Number;
            return new Decoded(null, null, notANumber ? null
                    : data.getValue() == null || data.getValue().getValue() == null ? ReadError.BAD_QUALITY
                    : ReadError.TYPE_MISMATCH);
        }
        Object value = convert(point, raw);
        return new Decoded(raw, value, value == null ? ReadError.TYPE_MISMATCH : null);
    }

    /** 状态码对应的原因；质量为「好」返回 null。 */
    static ReadError reason(StatusCode status) {
        if (status == null || status.isGood()) {
            return null;
        }
        long code = status.getValue() & 0xFFFF0000L;
        if (code == StatusCodes.Bad_NodeIdUnknown || code == StatusCodes.Bad_NodeIdInvalid
                || code == StatusCodes.Bad_AttributeIdInvalid) {
            return ReadError.NODE_NOT_FOUND;
        }
        if (code == StatusCodes.Bad_UserAccessDenied || code == StatusCodes.Bad_NotReadable
                || code == StatusCodes.Bad_SecurityModeInsufficient) {
            return ReadError.ACCESS_DENIED;
        }
        return ReadError.BAD_QUALITY;
    }

    /**
     * 换成数字（BigDecimal）、布尔或文字；数组、结构体等不支持的类型与 NaN 返回 null。
     * 单精度按它自己的十进制写法取，21.2 不会变成 21.200000762939453。
     */
    static Object plain(Object v) {
        if (v instanceof Float f) {
            return Float.isFinite(f) ? new BigDecimal(Float.toString(f)) : null;
        }
        if (v instanceof Double d) {
            return Double.isFinite(d) ? new BigDecimal(Double.toString(d)) : null;
        }
        if (v instanceof Number n) {
            // 含无符号整数，它们的 toString 就是十进制数
            return new BigDecimal(n.toString());
        }
        if (v instanceof LocalizedText t) {
            return t.getText();
        }
        if (v instanceof DateTime t) {
            return t.getJavaInstant().toString();
        }
        return v instanceof Boolean || v instanceof String ? v : null;
    }

    private static Object convert(Node p, Object raw) {
        if ("TEXT".equals(p.propertyType())) {
            return raw instanceof BigDecimal n ? n.toPlainString() : raw.toString();
        }
        if ("BOOL".equals(p.propertyType())) {
            return raw instanceof Boolean ? raw : raw instanceof BigDecimal n ? n.signum() != 0 : null;
        }
        BigDecimal number = raw instanceof BigDecimal n ? n
                : raw instanceof Boolean b ? (b ? BigDecimal.ONE : BigDecimal.ZERO) : null;
        if (number == null) {
            return null;
        }
        BigDecimal value = p.scale() == null ? number : number.multiply(p.scale());
        if (p.offset() != null) {
            value = value.add(p.offset());
        }
        value = value.signum() == 0 ? BigDecimal.ZERO : value.stripTrailingZeros();
        return value.scale() < 0 ? value.setScale(0) : value;
    }
}
