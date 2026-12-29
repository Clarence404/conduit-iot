package dev.conduit.collector.modbus;

import dev.conduit.collector.config.Point;
import dev.conduit.collector.config.Point.Area;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 把点表合成尽量少的读取（V1.1-B，纯函数）：同一区里相邻或间隔很小的合成一次。 */
public final class ReadPlan {

    /** 中间隔着不超过这么多个用不到的寄存器时仍合成一次：多读几个比多一次往返快。 */
    static final int MAX_GAP = 8;

    private ReadPlan() {
    }

    /** 一次读取与它覆盖的测点。 */
    public record Block(Area area, int address, int count, List<Point> points) {
    }

    /** 合成读取。 */
    public static List<Block> of(List<Point> points) {
        List<Point> sorted = points.stream()
                .sorted(Comparator.comparing(Point::area).thenComparingInt(Point::address)).toList();
        List<Block> blocks = new ArrayList<>();
        List<Point> current = new ArrayList<>();
        int end = 0;
        for (Point p : sorted) {
            boolean joins = !current.isEmpty() && current.getFirst().area() == p.area()
                    && p.address() <= end + MAX_GAP
                    && Math.max(end, p.address() + p.length()) - current.getFirst().address() <= limit(p.area());
            if (!joins && !current.isEmpty()) {
                blocks.add(block(current, end));
                current = new ArrayList<>();
            }
            end = current.isEmpty() ? p.address() + p.length() : Math.max(end, p.address() + p.length());
            current.add(p);
        }
        if (!current.isEmpty()) {
            blocks.add(block(current, end));
        }
        return List.copyOf(blocks);
    }

    /** 每个测点单独一次：合在一起读被设备拒绝时用它找出是哪个测点。 */
    public static List<Block> single(List<Point> points) {
        return points.stream().map(p -> block(List.of(p), p.address() + p.length())).toList();
    }

    private static Block block(List<Point> points, int end) {
        Point first = points.getFirst();
        return new Block(first.area(), first.address(), end - first.address(), List.copyOf(points));
    }

    private static int limit(Area area) {
        return area.bits() ? ModbusClient.MAX_BITS : ModbusClient.MAX_REGISTERS;
    }
}
