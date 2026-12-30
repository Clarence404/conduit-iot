package dev.conduit.collector.modbus;

import dev.conduit.collector.config.Point;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;

/** 把读到的字节换算成测点的值（V1.1-B，纯函数）。倍率用十进制计算，231 × 0.1 得到 23.1 而不是 23.100000000000001。 */
public final class PointDecoder {

    private PointDecoder() {
    }

    /**
     * 换算一个测点。
     *
     * @param block 一次读取的数据
     * @param start 这次读取的起始地址
     * @return 上报的值；浮点数为 NaN 或无穷大时返回 null（没有有效读数）
     */
    public static Object decode(Point p, byte[] block, int start) {
        BigDecimal raw = raw(p, block, start);
        return raw == null ? null : convert(p, raw);
    }

    /** 没有乘倍率的原始值，试读时与换算后的值一起显示。 */
    public static BigDecimal raw(Point p, byte[] block, int start) {
        int at = p.address() - start;
        if (p.area().bits()) {
            return BigDecimal.valueOf(block[at / 8] >> (at % 8) & 1);
        }
        ByteBuffer b = ByteBuffer.wrap(ordered(p, block, at * 2));
        return switch (p.type()) {
            case INT16 -> BigDecimal.valueOf(b.getShort());
            case UINT16 -> BigDecimal.valueOf(b.getShort() & 0xFFFF);
            case BIT -> BigDecimal.valueOf((b.getShort() & 0xFFFF) >> p.bit() & 1);
            case INT32 -> BigDecimal.valueOf(b.getInt());
            case UINT32 -> BigDecimal.valueOf(b.getInt() & 0xFFFFFFFFL);
            case INT64 -> BigDecimal.valueOf(b.getLong());
            case UINT64 -> new BigDecimal(new BigInteger(1, b.array()));
            case FLOAT32 -> {
                float f = b.getFloat();
                yield Float.isFinite(f) ? new BigDecimal(Float.toString(f)) : null;
            }
            case FLOAT64 -> {
                double d = b.getDouble();
                yield Double.isFinite(d) ? new BigDecimal(Double.toString(d)) : null;
            }
        };
    }

    private static Object convert(Point p, BigDecimal raw) {
        if ("BOOL".equals(p.propertyType())) {
            return raw.signum() != 0;
        }
        BigDecimal value = p.scale() == null ? raw : raw.multiply(p.scale());
        if (p.offset() != null) {
            value = value.add(p.offset());
        }
        value = value.signum() == 0 ? BigDecimal.ZERO : value.stripTrailingZeros();
        // 1E+3 这样的写法改回 1000
        return value.scale() < 0 ? value.setScale(0) : value;
    }

    /** 取出这个测点的字节，排成高位在前。 */
    private static byte[] ordered(Point p, byte[] block, int from) {
        int words = p.type().registers();
        Point.ByteOrder order = p.byteOrder() == null ? Point.ByteOrder.ABCD : p.byteOrder();
        byte[] out = new byte[words * 2];
        for (int w = 0; w < words; w++) {
            int source = from + (order.wordsReversed() ? words - 1 - w : w) * 2;
            out[w * 2] = block[source + (order.bytesSwapped() ? 1 : 0)];
            out[w * 2 + 1] = block[source + (order.bytesSwapped() ? 0 : 1)];
        }
        return out;
    }
}
