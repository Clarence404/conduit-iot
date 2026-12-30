package dev.conduit.collector.poll;

/** 读取失败的原因，报给平台显示（V1.1-B）。 */
public enum ReadError {
    /** 连不上这个地址。 */
    CONNECT_FAILED,
    /** 连上了，但没有在时间内回应。 */
    TIMEOUT,
    /** 串口服务器说后面的设备没有回应（多半是站号不对或设备没通电）。 */
    NO_RESPONSE,
    /** 设备说这个地址不存在或不能这样读。 */
    BAD_ADDRESS,
    /** 设备忙或内部故障。 */
    DEVICE_ERROR,
    /** 回应对不上（多半是报文格式选错了）。 */
    BAD_REPLY
}
