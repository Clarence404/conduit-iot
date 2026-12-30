package dev.conduit.collector.poll;

import java.util.function.Function;

/**
 * 定时读一台设备。
 *
 * @param deviceKey       设备 Key
 * @param productKey      设备所属产品
 * @param intervalSeconds 多久读一次
 * @param reader          用给定的连接读一遍，不抛读取失败的异常
 */
public record PollTask<C extends Connection>(String deviceKey, String productKey, int intervalSeconds,
                                             Function<C, ReadResult> reader) {
}
