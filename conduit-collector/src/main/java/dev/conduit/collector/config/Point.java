package dev.conduit.collector.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;

/**
 * 点表的一行：一个测点从哪里读、怎么换算（V1.1-B）。
 *
 * @param property     测点标识
 * @param propertyType 测点在物模型中的类型（DOUBLE / INT / BOOL / ENUM）
 * @param area         寄存器区
 * @param address      从 0 开始的协议地址（说明书写 40001 的，区为保持寄存器、地址为 0）
 * @param type         寄存器里存的数据类型；线圈与离散输入忽略
 * @param byteOrder    字节顺序；空为 ABCD
 * @param bit          type 为 BIT 时取第几位（0 为最低位）
 * @param scale        倍率，空为 1
 * @param offset       加上的偏移，空为 0
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Point(String property, String propertyType, Area area, int address, Type type, ByteOrder byteOrder,
                    Integer bit, BigDecimal scale, BigDecimal offset) {

    /** 寄存器区，与功能码一一对应。 */
    public enum Area {
        COIL(1, true), DISCRETE_INPUT(2, true), HOLDING_REGISTER(3, false), INPUT_REGISTER(4, false);

        private final int function;
        private final boolean bits;

        Area(int function, boolean bits) {
            this.function = function;
            this.bits = bits;
        }

        public int function() {
            return function;
        }

        /** 每个地址是一个位（线圈、离散输入）而不是 16 位寄存器。 */
        public boolean bits() {
            return bits;
        }
    }

    /** 寄存器里的数据类型与占用的寄存器数。 */
    public enum Type {
        INT16(1), UINT16(1), BIT(1), INT32(2), UINT32(2), FLOAT32(2), INT64(4), UINT64(4), FLOAT64(4);

        private final int registers;

        Type(int registers) {
            this.registers = registers;
        }

        public int registers() {
            return registers;
        }
    }

    /** 字节顺序，按 32 位的 4 个字节命名；16 位只看字节是否对调，64 位同样按「寄存器顺序」与「寄存器内字节」理解。 */
    public enum ByteOrder {
        ABCD(false, false), CDAB(true, false), BADC(false, true), DCBA(true, true);

        private final boolean wordsReversed;
        private final boolean bytesSwapped;

        ByteOrder(boolean wordsReversed, boolean bytesSwapped) {
            this.wordsReversed = wordsReversed;
            this.bytesSwapped = bytesSwapped;
        }

        /** 低位寄存器在前。 */
        public boolean wordsReversed() {
            return wordsReversed;
        }

        /** 每个寄存器内两个字节对调。 */
        public boolean bytesSwapped() {
            return bytesSwapped;
        }
    }

    /** 占用的地址数。 */
    public int length() {
        return area.bits() || type == null ? 1 : type.registers();
    }
}
