package dev.conduit.common.command;

import java.time.Duration;
import java.util.List;

/**
 * 下行指令总线：server 发布，transport 以消费组拉取并下发给设备。
 * 与上行 {@code MessageBus} 分开，语义同为至少一次（先处理后 ack，崩溃遗留条目靠认领接手）。
 */
public interface DownlinkBus {

    /** 追加一条指令，返回流条目 id。 */
    String publish(DownlinkCommand command);

    /** 幂等地创建消费组（自头部起）。 */
    void ensureGroup(String group);

    /** 读取组内尚未投递的新指令，最多等待 block。 */
    List<DownlinkDelivery> read(String group, String consumer, int count, Duration block);

    /** 认领空闲不少于 minIdle 的未确认条目，deliveryCount 为既有次数加 1。 */
    List<DownlinkDelivery> claimStale(String group, String consumer, Duration minIdle, int count);

    /** 确认已处理，ids 为空时什么也不做。 */
    void ack(String group, List<String> ids);
}
