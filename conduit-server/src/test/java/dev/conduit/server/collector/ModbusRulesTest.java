package dev.conduit.server.collector;

import dev.conduit.server.collector.CollectorDtos.AddressSpec;
import dev.conduit.server.collector.CollectorDtos.PointSpec;
import dev.conduit.server.thingmodel.DataType;
import dev.conduit.server.thingmodel.ProductProperty;
import dev.conduit.server.web.ApiException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 点表与采集地址的校验：每种写错都指出第几行、哪一项；写对的补齐缺省、去掉无用字段。 */
class ModbusRulesTest {

    private static final Map<String, ProductProperty> MODEL = Map.of("t", property(DataType.DOUBLE, null),
            "on", property(DataType.BOOL, null), "note", property(DataType.TEXT, null),
            "sum", property(DataType.DOUBLE, "t + 1"));

    private static ProductProperty property(DataType type, String expression) {
        ProductProperty p = new ProductProperty();
        p.setDataType(type);
        p.setExpression(expression);
        return p;
    }

    private static PointSpec p(String property, String area, Integer address, String type) {
        return new PointSpec(property, area, address, type, null, null, null, null);
    }

    private static void rejects(String key, PointSpec... points) {
        assertThatThrownBy(() -> ModbusRules.points(List.of(points), MODEL))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getMessage()).contains(key));
    }

    @Test
    void namesTheRowAndField() {
        rejects("INVALID_MODBUS_POINT.property", p("x", "COIL", 0, null));
        rejects("INVALID_MODBUS_POINT.property", p("note", "HOLDING_REGISTER", 0, "INT16"));
        rejects("INVALID_MODBUS_POINT.property", p("sum", "HOLDING_REGISTER", 0, "INT16"));
        rejects("INVALID_MODBUS_POINT.duplicate", p("t", "HOLDING_REGISTER", 0, "INT16"), p("t", "COIL", 1, null));
        rejects("INVALID_MODBUS_POINT.area", p("t", "HOLDING", 0, "INT16"));
        rejects("INVALID_MODBUS_POINT.dataType", p("t", "HOLDING_REGISTER", 0, null));
        rejects("INVALID_MODBUS_POINT.address", p("t", "HOLDING_REGISTER", 65535, "FLOAT32"));
        rejects("INVALID_MODBUS_POINT.address", p("t", "HOLDING_REGISTER", null, "INT16"));
        rejects("INVALID_MODBUS_POINT.bit", p("on", "HOLDING_REGISTER", 1, "BIT"));
        rejects("INVALID_MODBUS_POINT.byteOrder", new PointSpec("t", "HOLDING_REGISTER", 0, "INT32", "AB", null, null, null));
        rejects("INVALID_MODBUS_POINT.scale", new PointSpec("t", "HOLDING_REGISTER", 0, "INT16", null, null, BigDecimal.ZERO, null));
        rejects("INVALID_MODBUS_POINT.scale", new PointSpec("t", "HOLDING_REGISTER", 0, "INT16", null, null, new BigDecimal("1e900"), null));
        assertThatThrownBy(() -> ModbusRules.points(Collections.nCopies(201, null), MODEL))
                .hasMessageContaining("TOO_MANY_MODBUS_POINTS");
        assertThatThrownBy(() -> ModbusRules.points(Collections.singletonList(null), MODEL))
                .hasMessageContaining("INVALID_MODBUS_POINT.property");
    }

    @Test
    void dropsFieldsThatDoNotApply() {
        assertThat(ModbusRules.points(List.of(
                new PointSpec("on", "COIL", 7, "INT32", "DCBA", 3, BigDecimal.TEN, BigDecimal.ONE),
                new PointSpec("t", "INPUT_REGISTER", 65534, "FLOAT32", "ABCD", 3, BigDecimal.TEN, null)), MODEL))
                .containsExactly(p("on", "COIL", 7, null),
                        new PointSpec("t", "INPUT_REGISTER", 65534, "FLOAT32", null, null, BigDecimal.TEN, null));
    }

    @Test
    void checksAddresses() {
        assertThat(ModbusRules.address("d", new AddressSpec(" 10.0.0.8 ", null, null, null, null)))
                .isEqualTo(new AddressSpec("10.0.0.8", 502, "TCP", 1, 60));
        for (Object[] c : new Object[][]{{new AddressSpec("", 1, null, 1, 1), "host"},
                {new AddressSpec("http://x", 1, null, 1, 1), "host"}, {new AddressSpec("a", 0, null, 1, 1), "port"},
                {new AddressSpec("a", 1, "RTU", 1, 1), "framing"}, {new AddressSpec("a", 1, null, 256, 1), "unitId"},
                {new AddressSpec("a", 1, null, 1, 0), "interval"}}) {
            assertThatThrownBy(() -> ModbusRules.address("d", (AddressSpec) c[0])).hasMessageContaining((String) c[1]);
        }
    }
}
