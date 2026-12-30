package dev.conduit.server.pipeline;

/**
 * 死信原因，写入死信流记录的 reason 字段并作为 conduit.pipeline.dead 指标的标签。
 * 除 MAX_DELIVERY_EXCEEDED（投递超过 maxDeliveries 次）、PROCESSING_ERROR（意外错误）、
 * FIELD_TYPE_CONFLICT（InfluxDB 拒绝写入）外，均由 {@link DecodeException} 携带，表示消息本身有问题、重试无益。
 * UNSUPPORTED_TYPE 用于流水线不处理的消息类型（EVENT，以及新增类型却未在流水线分流时的兜底），重试无益。
 * FIELD_REJECTED 较特殊：全部测点被拒绝时整条进死信；部分被拒绝时仅另留一条记录，其余测点照常写入并 ACK。
 */
public enum DeadReason {
    MALFORMED_ENVELOPE,
    MALFORMED_JSON,
    INVALID_PARAMS,
    UNKNOWN_DEVICE,
    DEVICE_DISABLED,
    /** 设备所属租户已停用（已连接的设备在停用后继续上报）。 */
    TENANT_DISABLED,
    PRODUCT_MISMATCH,
    TS_OUT_OF_RANGE,
    FIELD_TYPE_CONFLICT,
    UNSUPPORTED_TYPE,
    MAX_DELIVERY_EXCEEDED,
    PROCESSING_ERROR,
    UNKNOWN_CODEC,
    FIELD_REJECTED,
    /** 设备指令回执不合法（不是 JSON、缺 id、code 不是整数、超长等），不影响指令状态。 */
    INVALID_REPLY,
    /** 回执或下发结果找不到对应指令（id 不存在，或不属于该设备 / 租户），不改变任何记录。 */
    UNKNOWN_COMMAND,
    /**
     * 设备影子上行报文（up/shadow）不合法（不是 JSON、method 未知、version 不是非负整数、超长等），
     * 或确认的版本高于平台当前版本（设备伪造或数据回滚）；不改变影子状态。
     */
    INVALID_SHADOW,
    /** 设备凭据轮换确认（up/credential）不合法（不是 JSON、缺 id、code 不是整数、message 超长或含 NUL）；不改变轮换状态。 */
    INVALID_CREDENTIAL_ACK,
    /** 凭据轮换确认按租户 + 设备 + id 找不到对应轮换（id 不存在、属于别的设备，或轮换随设备删除）；不改变任何记录。 */
    UNKNOWN_ROTATION,
    /**
     * 设备 OTA 上报（up/ota）不合法（不是 JSON、method 缺失或未知、version 不合规则、step 未知、percent 不是 0～100 的整数、
     * FAILED 时 code 缺失或为 0、id / message 超长或含 NUL）；不改变升级状态与设备固件版本。
     */
    INVALID_OTA,
    /** OTA 进度上报按租户 + 设备 + id 找不到对应升级（id 不存在、属于别的设备，或升级随设备删除）；不改变任何记录。 */
    UNKNOWN_UPGRADE,
    /**
     * 经网关上报的子设备消息未通过绑定校验（V0.4-D spec 6.3）：子设备不存在、未绑定或绑定到别的网关、网关不存在、
     * 网关停用或退役、网关所在租户停用、子设备与网关不同租户。逐条判断，只影响不合格的那一条。
     */
    SUB_DEVICE_NOT_BOUND,
    /**
     * 网关批量报文（up/sub/*）拆分失败（V0.4-D spec 6.1）：非 JSON、devices 缺失 / 为空 / 超 200 个、条目缺 deviceKey 或
     * deviceKey 非法、报文超限。由 transport 直接写死信流（detail 为原因码），server 流水线不产生；列在这里使原因名集中可查。
     */
    INVALID_GATEWAY_BATCH,
    /** 采集程序的报文（up/collector，V1.1-B）不合法：不是 JSON、method 未知、缺必需字段或过大。 */
    INVALID_COLLECTOR
}
