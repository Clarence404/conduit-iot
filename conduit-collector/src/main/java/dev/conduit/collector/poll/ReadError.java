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
    BAD_REPLY,

    // ---- OPC UA（V1.1-C）

    /** 服务器还没有信任采集程序的证书。 */
    NOT_TRUSTED_BY_SERVER,
    /** 平台上还没有信任这个服务器的证书。 */
    SERVER_CERT_UNTRUSTED,
    /** 服务器的证书与信任过的不同。 */
    SERVER_CERT_CHANGED,
    /** 服务器不支持所选的加密方式。 */
    SECURITY_UNSUPPORTED,
    /** 服务器不允许所选的登录方式（匿名或用户名密码）。 */
    LOGIN_UNSUPPORTED,
    /** 账号或密码不对。 */
    LOGIN_FAILED,
    /** 现场的配置文件里没有这个账号。 */
    ACCOUNT_MISSING,
    /** 没有这个节点。 */
    NODE_NOT_FOUND,
    /** 没有读取权限。 */
    ACCESS_DENIED,
    /** 服务器说这个值不可信（质量不是「好」）。 */
    BAD_QUALITY,
    /** 值的类型与测点对不上，如文字对应到数值测点。 */
    TYPE_MISMATCH
}
