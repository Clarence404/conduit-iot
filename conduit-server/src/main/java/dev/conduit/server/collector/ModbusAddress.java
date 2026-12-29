package dev.conduit.server.collector;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

/** 一台设备的采集地址（V1.1-B）。 */
@Getter
@Setter
@TableName("modbus_address")
public class ModbusAddress {
    @TableId(type = IdType.INPUT)
    private Long deviceId;
    private Long tenantId;
    private String host;
    private Integer port;
    private String framing;
    private Integer unitId;
    private Integer intervalSeconds;
}
