package dev.conduit.collector.modbus;

import dev.conduit.collector.config.Point;
import dev.conduit.collector.config.Point.Area;
import dev.conduit.collector.config.Point.Type;
import dev.conduit.collector.modbus.ReadPlan.Block;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** 合并读取：相邻合并、隔得远分开、不同区分开、不超过协议上限。 */
class ReadPlanTest {

    private static Point p(Area area, int address, Type type) {
        return new Point(area + "-" + address, "DOUBLE", area, address, type, null, null, null, null);
    }

    @Test
    void mergesNeighboursAndSmallGaps() {
        List<Block> blocks = ReadPlan.of(List.of(p(Area.HOLDING_REGISTER, 30, Type.INT16),
                p(Area.HOLDING_REGISTER, 0, Type.FLOAT32), p(Area.HOLDING_REGISTER, 10, Type.INT16),
                p(Area.INPUT_REGISTER, 2, Type.INT16)));
        assertThat(blocks).extracting(Block::area, Block::address, Block::count).containsExactly(
                org.assertj.core.groups.Tuple.tuple(Area.HOLDING_REGISTER, 0, 11),
                org.assertj.core.groups.Tuple.tuple(Area.HOLDING_REGISTER, 30, 1),
                org.assertj.core.groups.Tuple.tuple(Area.INPUT_REGISTER, 2, 1));
    }

    @Test
    void neverExceedsTheProtocolLimit() {
        List<Point> points = IntStream.range(0, 100).mapToObj(i -> p(Area.HOLDING_REGISTER, i * 2, Type.FLOAT32)).toList();
        List<Block> blocks = ReadPlan.of(points);
        assertThat(blocks).allSatisfy(b -> assertThat(b.count()).isLessThanOrEqualTo(125));
        assertThat(blocks.stream().mapToInt(b -> b.points().size()).sum()).isEqualTo(100);
        assertThat(ReadPlan.of(IntStream.range(0, 2001).mapToObj(i -> p(Area.COIL, i, null)).toList()))
                .extracting(Block::count).containsExactly(2000, 1);
    }

    /** 同一个寄存器取不同的位，或同一地址按两种类型读，都算在同一次里。 */
    @Test
    void overlappingPointsShareOneRead() {
        assertThat(ReadPlan.of(List.of(p(Area.HOLDING_REGISTER, 5, Type.FLOAT64), p(Area.HOLDING_REGISTER, 5, Type.INT16),
                p(Area.HOLDING_REGISTER, 6, Type.BIT)))).singleElement()
                .satisfies(b -> assertThat(b.count()).isEqualTo(4));
    }
}
