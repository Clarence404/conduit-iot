package dev.conduit.common.message;

/**
 * 上行消息类型，由 conduit-transport 根据 MQTT topic 判定，决定 server 流水线走哪条处理分支。
 */
public enum MessageType {
    /** 属性上报（遥测数据），进入解码、物模型校验并写 InfluxDB / 最新值 Redis。 */
    PROPERTY,
    /** 事件上报。 */
    EVENT,
    /** 设备上线（来自 EMQX 连接事件），更新在线状态。 */
    PRESENCE_CONNECTED,
    /** 设备下线（来自 EMQX 断开事件），更新在线状态。 */
    PRESENCE_DISCONNECTED,
    /** 设备对下发指令的回复（up/reply），server 据此推进指令状态。 */
    COMMAND_REPLY,
    /** transport 报告某条指令的下发结果（已发出 / 未发出 / 未知）。 */
    COMMAND_DISPATCH,
    /** 设备影子上报（up/shadow），含 reported 与对期望版本的确认；不发业务回执。 */
    SHADOW,
    /** 设备对凭据轮换的确认（up/credential），server 据此推进轮换；不发业务回执。 */
    CREDENTIAL_ACK,
    /** 设备上报的固件升级进度与结果（up/ota），server 据此推进升级；不发业务回执。 */
    OTA,
    /** 现场采集程序取配置、报告读取情况与试读结果（up/collector，V1.1-B）；不发业务回执。 */
    COLLECTOR
}
