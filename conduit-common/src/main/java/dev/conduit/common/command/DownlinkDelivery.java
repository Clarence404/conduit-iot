package dev.conduit.common.command;

/**
 * 从下行流读到的一次投递。
 *
 * @param id            流条目 id，用于 ack
 * @param command       解码后的指令
 * @param deliveryCount 累计投递次数（首次读取为 1，认领后加 1）
 */
public record DownlinkDelivery(String id, DownlinkCommand command, long deliveryCount) {
}
