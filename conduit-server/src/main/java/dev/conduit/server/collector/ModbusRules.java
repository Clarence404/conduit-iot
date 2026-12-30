package dev.conduit.server.collector;

import dev.conduit.server.collector.CollectorDtos.AddressSpec;
import dev.conduit.server.collector.CollectorDtos.PointSpec;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.web.ApiException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 点表与采集地址的校验（V1.1-B，纯函数）：返回补齐缺省值、去掉无用字段后的内容。 */
final class ModbusRules {

    /** 每个产品最多多少行。 */
    static final int MAX_POINTS = 200;
    private static final Set<String> BIT_AREAS = Set.of("COIL", "DISCRETE_INPUT");
    private static final Set<String> REGISTER_AREAS = Set.of("HOLDING_REGISTER", "INPUT_REGISTER");
    private static final Map<String, Integer> REGISTERS = Map.of("INT16", 1, "UINT16", 1, "BIT", 1, "INT32", 2,
            "UINT32", 2, "FLOAT32", 2, "INT64", 4, "UINT64", 4, "FLOAT64", 4);
    private static final Set<String> BYTE_ORDERS = Set.of("ABCD", "CDAB", "BADC", "DCBA");
    /** 主机名或 IPv4 地址。 */
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?");

    private ModbusRules() {
    }

    /**
     * 校验点表。
     *
     * @param properties 产品的物模型
     * @throws ApiException 400 INVALID_MODBUS_POINT（带 path 与行号）、TOO_MANY_MODBUS_POINTS
     */
    static List<PointSpec> points(List<PointSpec> points, Map<String, ProductProperty> properties) {
        if (points.size() > MAX_POINTS) {
            throw ApiException.badRequest("TOO_MANY_MODBUS_POINTS", null, MAX_POINTS);
        }
        Set<String> seen = new HashSet<>();
        PointSpec[] out = new PointSpec[points.size()];
        for (int i = 0; i < out.length; i++) {
            PointSpec p = points.get(i);
            ProductProperty property = p == null || p.property() == null ? null : properties.get(p.property());
            if (property == null || property.getDataType() == DataType.TEXT || property.getExpression() != null) {
                throw bad(i, "property", "property", p == null ? null : p.property());
            }
            if (!seen.add(p.property())) {
                throw bad(i, "property", "duplicate", p.property());
            }
            out[i] = point(i, p, property.getDataType());
        }
        return List.of(out);
    }

    private static PointSpec point(int row, PointSpec p, DataType propertyType) {
        boolean bits = p.area() != null && BIT_AREAS.contains(p.area());
        if (!bits && (p.area() == null || !REGISTER_AREAS.contains(p.area()))) {
            throw bad(row, "area", "area", p.property());
        }
        if (!bits && (p.dataType() == null || !REGISTERS.containsKey(p.dataType()))) {
            throw bad(row, "dataType", "dataType", p.property());
        }
        int length = bits ? 1 : REGISTERS.get(p.dataType());
        if (p.address() == null || p.address() < 0 || p.address() + length > 65536) {
            throw bad(row, "address", "address", p.property());
        }
        boolean bit = !bits && "BIT".equals(p.dataType());
        if (bit && (p.bit() == null || p.bit() < 0 || p.bit() > 15)) {
            throw bad(row, "bit", "bit", p.property());
        }
        String order = bits || bit && p.byteOrder() == null || p.byteOrder() == null || p.byteOrder().equals("ABCD")
                ? null : p.byteOrder();
        if (order != null && !BYTE_ORDERS.contains(order)) {
            throw bad(row, "byteOrder", "byteOrder", p.property());
        }
        boolean scaled = propertyType != DataType.BOOL;
        if (scaled && p.scale() != null && (p.scale().signum() == 0 || extreme(p.scale()))
                || scaled && p.offset() != null && extreme(p.offset())) {
            throw bad(row, "scale", "scale", p.property());
        }
        return new PointSpec(p.property(), p.area(), p.address(), bits ? null : p.dataType(), order,
                bit ? p.bit() : null, scaled ? p.scale() : null, scaled ? p.offset() : null);
    }

    /** 位数离谱的数字会让每次换算都很慢，也不可能是真的倍率。 */
    private static boolean extreme(java.math.BigDecimal v) {
        return v.precision() > 20 || Math.abs(v.scale()) > 20;
    }

    private static ApiException bad(int row, String field, String variant, String property) {
        return ApiException.badRequest("INVALID_MODBUS_POINT", variant, row + 1, property == null ? "" : property)
                .with("path", "points[" + row + "]." + field);
    }

    /**
     * 校验一台设备的地址并补齐缺省值。
     *
     * @throws ApiException 400 INVALID_MODBUS_ADDRESS
     */
    static AddressSpec address(String deviceKey, AddressSpec a) {
        String host = a.host() == null ? "" : a.host().trim();
        String framing = a.framing() == null ? "TCP" : a.framing();
        int port = a.port() == null ? 502 : a.port();
        int unit = a.unitId() == null ? 1 : a.unitId();
        int interval = a.intervalSeconds() == null ? 60 : a.intervalSeconds();
        String problem = !HOST.matcher(host).matches() ? "host" : port < 1 || port > 65535 ? "port"
                : !framing.equals("TCP") && !framing.equals("RTU_OVER_TCP") ? "framing"
                : unit < 0 || unit > 255 ? "unitId" : interval < 1 || interval > 86400 ? "interval" : null;
        if (problem != null) {
            throw ApiException.badRequest("INVALID_MODBUS_ADDRESS", problem, deviceKey);
        }
        return new AddressSpec(host, port, framing, unit, interval);
    }
}
