package dev.conduit.collector.modbus;

import dev.conduit.collector.config.Point;
import dev.conduit.collector.config.Point.Area;
import dev.conduit.collector.config.Point.ByteOrder;
import dev.conduit.collector.config.Point.Type;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/** 寄存器内容到测点值的换算：类型、四种字节顺序、位、倍率。 */
class PointDecoderTest {

    private static Object decode(String hex, Type type, ByteOrder order, String scale, String offset) {
        return PointDecoder.decode(new Point("p", "DOUBLE", Area.HOLDING_REGISTER, 10, type, order, null,
                scale == null ? null : new BigDecimal(scale), offset == null ? null : new BigDecimal(offset)),
                HexFormat.of().parseHex(hex), 10);
    }

    private static Object decode(String hex, Type type, ByteOrder order) {
        return decode(hex, type, order, null, null);
    }

    @Test
    void readsIntegers() {
        assertThat(decode("FFFE", Type.INT16, null)).isEqualTo(new BigDecimal(-2));
        assertThat(decode("FFFE", Type.UINT16, null)).isEqualTo(new BigDecimal(65534));
        assertThat(decode("FEFF", Type.UINT16, ByteOrder.BADC)).isEqualTo(new BigDecimal(65534));
        assertThat(decode("FFFFFFFF", Type.UINT32, null)).isEqualTo(new BigDecimal(4294967295L));
        assertThat(decode("FFFFFFFF", Type.INT32, null)).isEqualTo(new BigDecimal(-1));
        assertThat(decode("FFFFFFFFFFFFFFFF", Type.UINT64, null)).isEqualTo(new BigDecimal("18446744073709551615"));
        assertThat(decode("0000000000000100", Type.INT64, null)).isEqualTo(new BigDecimal(256));
    }

    /** 0x12345678 的四种排列。 */
    @Test
    void readsAllByteOrders() {
        BigDecimal expected = new BigDecimal(0x12345678);
        assertThat(decode("12345678", Type.UINT32, ByteOrder.ABCD)).isEqualTo(expected);
        assertThat(decode("56781234", Type.UINT32, ByteOrder.CDAB)).isEqualTo(expected);
        assertThat(decode("34127856", Type.UINT32, ByteOrder.BADC)).isEqualTo(expected);
        assertThat(decode("78563412", Type.UINT32, ByteOrder.DCBA)).isEqualTo(expected);
        assertThat(decode("0000000000000100", Type.INT64, ByteOrder.CDAB))
                .isEqualTo(new BigDecimal(0x0100000000000000L));
    }

    @Test
    void readsFloatsAndSkipsInvalidOnes() {
        assertThat(decode("41B8CCCD", Type.FLOAT32, null)).isEqualTo(new BigDecimal("23.1"));
        assertThat(decode("CCCD41B8", Type.FLOAT32, ByteOrder.CDAB)).isEqualTo(new BigDecimal("23.1"));
        assertThat(decode("403719999999999A", Type.FLOAT64, null)).isEqualTo(new BigDecimal("23.1"));
        assertThat(decode("7FC00000", Type.FLOAT32, null)).isNull();
        assertThat(decode("7F800000", Type.FLOAT32, null)).isNull();
    }

    @Test
    void scalesInDecimal() {
        assertThat(decode("00E7", Type.INT16, null, "0.1", null)).isEqualTo(new BigDecimal("23.1"));
        assertThat(decode("000A", Type.INT16, null, "100", null).toString()).isEqualTo("1000");
        assertThat(decode("0000", Type.INT16, null, "0.1", "-40")).isEqualTo(new BigDecimal(-40));
        assertThat(decode("0000", Type.INT16, null, "0.01", null)).isEqualTo(BigDecimal.ZERO);
    }

    @Test
    void readsBits() {
        Point bit = new Point("p", "BOOL", Area.HOLDING_REGISTER, 11, Type.BIT, null, 9, null, null);
        assertThat(PointDecoder.decode(bit, HexFormat.of().parseHex("00000200"), 10)).isEqualTo(true);
        assertThat(PointDecoder.decode(bit, HexFormat.of().parseHex("02000100"), 10)).isEqualTo(false);
        Point coil = new Point("p", "BOOL", Area.COIL, 19, null, null, null, null, null);
        assertThat(PointDecoder.decode(coil, new byte[]{0, 2}, 10)).isEqualTo(true);
        assertThat(PointDecoder.decode(coil, new byte[]{2, 1}, 10)).isEqualTo(false);
    }
}
