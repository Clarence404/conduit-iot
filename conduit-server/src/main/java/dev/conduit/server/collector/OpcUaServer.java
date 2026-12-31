package dev.conduit.server.collector;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 网关要连的一个 OPC UA 服务器（V1.1-C）。含义见 {@link OpcUaDtos.ServerSpec}。 */
@Getter
@Setter
@TableName("opcua_server")
public class OpcUaServer {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long gatewayDeviceId;
    private String name;
    private String url;
    private String security;
    private String account;
    private String fingerprint;
}
