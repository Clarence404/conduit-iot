package dev.conduit.simulator;

import dev.conduit.collector.config.CollectorConfig.Framing;
import dev.conduit.collector.config.Point;
import dev.conduit.collector.config.Point.Area;
import dev.conduit.collector.config.Point.ByteOrder;
import dev.conduit.collector.config.Point.Type;
import dev.conduit.collector.modbus.ModbusClient;
import dev.conduit.collector.modbus.ModbusDeviceReader;
import dev.conduit.collector.poll.ReadResult;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 模拟电表按 V42 演示点表读得通：正常的一台全部有值，2 号只有开关读不了。 */
class ModbusMetersTest {

    private static final List<Point> POINTS = List.of(point("Ua", Area.HOLDING_REGISTER, 0, Type.FLOAT32, null),
            point("Ub", Area.HOLDING_REGISTER, 2, Type.FLOAT32, null), point("Uc", Area.HOLDING_REGISTER, 4, Type.FLOAT32, null),
            point("P", Area.HOLDING_REGISTER, 12, Type.INT16, "0.1"),
            new Point("switchOn", "BOOL", Area.COIL, 3, null, null, null, null, null));

    private static Point point(String id, Area area, int address, Type type, String scale) {
        return new Point(id, "DOUBLE", area, address, type, type == Type.FLOAT32 ? ByteOrder.CDAB : null, null,
                scale == null ? null : new BigDecimal(scale), null);
    }

    @Test
    void matchesTheDemoPointTable() throws Exception {
        ModbusMeters meters = new ModbusMeters(0);
        meters.start();
        try (ModbusClient client = new ModbusClient("127.0.0.1", meters.port(), Framing.TCP, 3000)) {
            ReadResult ok = new ModbusDeviceReader(1, POINTS).read(client);
            assertThat(ok.error()).isNull();
            assertThat(ok.pointErrors()).isEmpty();
            assertThat(((BigDecimal) ok.values().get("Ua")).doubleValue()).isBetween(216.0, 224.0);
            assertThat(((BigDecimal) ok.values().get("P")).doubleValue()).isBetween(10.0, 30.0);
            assertThat(ok.values().get("switchOn")).isInstanceOf(Boolean.class);
            ReadResult partial = new ModbusDeviceReader(2, POINTS).read(client);
            assertThat(partial.error()).isNull();
            assertThat(partial.values()).hasSize(4);
            assertThat(partial.pointErrors()).containsOnlyKeys("switchOn");
        }
        assertThat(ModbusMeters.silent(3, 16 * 60_000L)).isTrue();
        assertThat(ModbusMeters.silent(3, 0)).isFalse();
        assertThat(ModbusMeters.silent(1, 16 * 60_000L)).isFalse();
    }
}
