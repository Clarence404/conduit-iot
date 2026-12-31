package dev.conduit.server.collector;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 一台设备用哪个 OPC UA 连接（V1.1-C）。 */
@Getter
@Setter
@TableName("opcua_address")
public class OpcUaAddress {
    @TableId(type = IdType.INPUT)
    private Long deviceId;
    private Long tenantId;
    private Long serverId;
    private String nodeKey;
    private Integer intervalSeconds;
}
