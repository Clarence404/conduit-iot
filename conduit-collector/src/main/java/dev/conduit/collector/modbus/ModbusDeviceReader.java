package dev.conduit.collector.modbus;

import dev.conduit.collector.config.Point;
import dev.conduit.collector.modbus.ReadPlan.Block;
import dev.conduit.collector.poll.ReadError;
import dev.conduit.collector.poll.ReadResult;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 读一台 Modbus 设备的全部测点（V1.1-B）。合成一次读的几个测点被设备以「地址不存在」拒绝时，改为逐个读，
 * 找出有问题的那个，之后一直逐个读这几个，不影响其他测点；配置更新后重新合并。
 */
public final class ModbusDeviceReader {

    private final int unitId;
    private List<Block> plan;

    public ModbusDeviceReader(int unitId, List<Point> points) {
        this.unitId = unitId;
        this.plan = ReadPlan.of(points);
    }

    /** 读一遍。 */
    public ReadResult read(ModbusClient client) {
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, ReadError> bad = new TreeMap<>();
        List<Block> next = new ArrayList<>();
        try {
            for (Block block : plan) {
                try {
                    decode(block, client, values);
                    next.add(block);
                } catch (ModbusException e) {
                    if (!badAddress(e)) {
                        throw e;
                    }
                    List<Block> singles = ReadPlan.single(block.points());
                    next.addAll(singles);
                    if (singles.size() == 1) {
                        bad.put(block.points().getFirst().property(), ReadError.BAD_ADDRESS);
                        continue;
                    }
                    for (Block single : singles) {
                        try {
                            decode(single, client, values);
                        } catch (ModbusException one) {
                            if (!badAddress(one)) {
                                throw one;
                            }
                            bad.put(single.points().getFirst().property(), ReadError.BAD_ADDRESS);
                        }
                    }
                }
            }
        } catch (IOException e) {
            return ReadResult.failed(reason(e));
        }
        plan = List.copyOf(next);
        return ReadResult.of(values, bad);
    }

    private void decode(Block block, ModbusClient client, Map<String, Object> values) throws IOException {
        byte[] data = client.read(unitId, block.area(), block.address(), block.count());
        for (Point p : block.points()) {
            Object value = PointDecoder.decode(p, data, block.address());
            if (value != null) {
                values.put(p.property(), value);
            }
        }
    }

    private static boolean badAddress(ModbusException e) {
        return e.code() >= 1 && e.code() <= 3;
    }

    /** 把异常归到给用户看的原因。 */
    public static ReadError reason(IOException e) {
        if (e instanceof ModbusException m) {
            return badAddress(m) ? ReadError.BAD_ADDRESS
                    : m.code() == 10 || m.code() == 11 ? ReadError.NO_RESPONSE : ReadError.DEVICE_ERROR;
        }
        if (e instanceof ConnectException || e instanceof NoRouteToHostException || e instanceof UnknownHostException) {
            return ReadError.CONNECT_FAILED;
        }
        if (e instanceof SocketTimeoutException) {
            // 建连超时与读超时是同一个类，只能看文字
            return String.valueOf(e.getMessage()).toLowerCase().contains("connect") ? ReadError.CONNECT_FAILED
                    : ReadError.TIMEOUT;
        }
        return ReadError.BAD_REPLY;
    }
}
