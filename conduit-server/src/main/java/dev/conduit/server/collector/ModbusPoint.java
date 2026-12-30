package dev.conduit.server.collector;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;

/** 点表的一行（V1.1-B）：产品的一个测点从哪里读、怎么换算。含义见 {@link CollectorDtos.PointSpec}。 */
@Getter
@Setter
@TableName("modbus_point")
public class ModbusPoint {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long tenantId;
    private Long productId;
    private String property;
    private String area;
    private Integer address;
    private String dataType;
    private String byteOrder;
    private Integer bitIndex;
    private BigDecimal scale;
    private BigDecimal offsetValue;
}
