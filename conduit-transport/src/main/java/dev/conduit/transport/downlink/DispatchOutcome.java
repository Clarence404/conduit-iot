package dev.conduit.transport.downlink;

/**
 * 一次下行发布得到的 broker 应答：EMQX 已以成功码回 PUBACK（{@link #SENT}），
 * 或 PUBACK 原因码为「无匹配订阅者」（{@link #NO_SUBSCRIBER}，确定没有送达任何设备）。
 * 其他错误码、断线与超时不在此列，以异常完成的 future 表示（结果未知，不 ack，留给重试或认领）。
 */
public enum DispatchOutcome {
    SENT,
    NO_SUBSCRIBER
}
